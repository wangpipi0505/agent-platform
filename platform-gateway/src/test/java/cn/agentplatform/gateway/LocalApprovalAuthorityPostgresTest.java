package cn.agentplatform.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.ServiceTokens;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(classes = GatewayApplication.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Transactional
class LocalApprovalAuthorityPostgresTest {
    private static final String TENANT = "test-local-revocation";
    private static final AtomicInteger forwarded = new AtomicInteger();
    private static final String OLD_KEY = System.getProperty("agent.jwt.secret");
    private static HttpServer monitor;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) throws Exception {
        monitor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        monitor.createContext("/admin/approvals/", exchange -> {
            forwarded.incrementAndGet();
            byte[] body = "{\"code\":\"OK\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        monitor.start();
        String key = UUID.randomUUID().toString();
        System.setProperty("agent.jwt.secret", key);
        properties.add("agent.security.jwt-secret", () -> System.getenv().getOrDefault("AGENT_JWT_SECRET", key));
        properties.add("agent.security.mode", () -> "dev-hmac");
        properties.add("agent.dev-auth", () -> "true");
        properties.add("agent.services.monitor", () -> "http://127.0.0.1:" + monitor.getAddress().getPort());
    }

    @AfterAll static void stop() {
        monitor.stop(0);
        if (OLD_KEY == null) System.clearProperty("agent.jwt.secret");
        else System.setProperty("agent.jwt.secret", OLD_KEY);
    }

    private String account(String principal, String roles) {
        String username = "um03-" + UUID.randomUUID();
        db.update("""
                insert into gateway.account_mapping
                (tenant_id, username, principal_id, roles, credential_salt, credential_hash)
                values (?, ?, ?, ?, '0123456789abcdef0123456789abcdef',
                        '9a19fad3b53bac1dd0cbe7d48140f9cc3ef7bdbf1c62df7e574bf545d273be17')
                """, TENANT, username, principal, roles);
        return username;
    }

    private String login(String username) throws Exception {
        String response = mvc.perform(post("/auth/login").contentType("application/json")
                        .content(Json.write(Map.of("username", username, "password", "u18-vector"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return Json.read(response).path("data").path("accessToken").asText();
    }

    private ResultActions decision(String token) throws Exception {
        return mvc.perform(post("/admin/approvals/r_synthetic/n_synthetic")
                .header("Authorization", "Bearer " + token).contentType("application/json")
                .content("{\"decision\":\"REJECT\"}"));
    }

    @Test void disabledMappingNeverDispatchesEvenWithAnActiveAlias() throws Exception {
        String user = account("shared", "APPROVER");
        account("shared", "APPROVER");
        String token = login(user);
        decision(token).andExpect(status().isOk());
        int before = forwarded.get();
        db.update("update gateway.account_mapping set status='DISABLED' where username=?", user);
        decision(token).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("LOCAL_ACCOUNT_REVOKED"));
        assertThat(forwarded.get()).isEqualTo(before);
    }

    @Test void oldRoleSnapshotIsRefusedBeforeDispatch() throws Exception {
        String user = account("reviewer", "VIEWER,APPROVER");
        String token = login(user);
        db.update("update gateway.account_mapping set roles='VIEWER' where username=?", user);
        int before = forwarded.get();
        decision(token).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("LOCAL_ACCOUNT_ROLES_CHANGED"));
        assertThat(forwarded.get()).isEqualTo(before);
    }

    @Test void legacyTicketUsesUniqueMappingAndRequiresLoginOnAmbiguity() throws Exception {
        String user = account("legacy", "APPROVER");
        var actor = new Actor(TENANT, "legacy", Set.of("APPROVER"), Map.of("region", Set.of("LOCAL")));
        String legacy = ServiceTokens.userToken(actor, 3600);
        decision(legacy).andExpect(status().isOk());
        db.update("update gateway.account_mapping set status='DISABLED' where username=?", user);
        decision(legacy).andExpect(status().isForbidden());
        account("legacy", "APPROVER");
        int before = forwarded.get();
        decision(legacy).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("LOCAL_LOGIN_REQUIRED"));
        assertThat(forwarded.get()).isEqualTo(before);
    }

    @Test void boundTicketDoesNotFollowAnIdentityReassignment() throws Exception {
        String user = account("before", "APPROVER");
        String token = login(user);
        db.update("update gateway.account_mapping set principal_id='after' where username=?", user);
        account("before", "APPROVER");
        decision(token).andExpect(status().isForbidden());
    }

    @Test void explicitDevLoginRemainsUsableWithoutAMapping() throws Exception {
        String response = mvc.perform(post("/auth/dev-token")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        decision(Json.read(response).path("data").path("accessToken").asText()).andExpect(status().isOk());
    }
}
