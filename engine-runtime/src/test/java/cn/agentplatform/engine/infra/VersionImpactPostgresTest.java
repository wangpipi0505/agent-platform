package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.engine.api.VersionImpactController;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named="ENGINE_PG_TEST", matches="true")
class VersionImpactPostgresTest {
    static JdbcTemplate db;
    static TransactionTemplate transaction;
    static String tenant = "impact-" + UUID.randomUUID();
    static final String APP = "impact-fixture";
    static final String CONTRACT = Digest.sha256("frozen-contract");

    @BeforeAll
    static void connect() {
        var source = new DriverManagerDataSource(EngineTestDatabase.url(), EngineTestDatabase.user(), EngineTestDatabase.password());
        Flyway.configure().dataSource(source).schemas("engine").defaultSchema("engine")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        db = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @Test
    void scopedPublishedRuntimeCountsAndUnknownsThroughHttp() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            try {
                var first = run(tenant, APP, "WAITING_APPROVAL", 2);
                String active = session(tenant, APP, 2);
                turn(active, 1, first);
                turn(active, 2, run(tenant, APP, "RUNNING", 2));
                long second = run(tenant, APP, "WAITING_EXTERNAL", 2);
                turn(session(tenant, APP, 2), 1, second);
                call(first, 1, "write", "REGISTERED", false, CONTRACT);
                call(second, 1, "write", "SUBMITTED", false, CONTRACT);
                call(first, 2, "read", "EXECUTING", false, CONTRACT);
                call(first, 3, "write", "REGISTERED", true, CONTRACT);
                call(first, 4, "write", "SUCCEEDED", false, CONTRACT);
                // This registered call never took the required RUNNING lease before its run finished.
                call(run(tenant, APP, "SUCCEEDED", 2), 1, "write", "REGISTERED", false, CONTRACT);
                turn(session(tenant, APP, 1), 1, run(tenant, APP, "SUCCEEDED", 1));
                turn(session(tenant, APP, 3), 1, run(tenant, APP, "FAILED", 3));
                call(run(tenant, APP, "RUNNING", 3), 1, "write", "SUBMITTED", false, Digest.sha256("other-contract"));
                var other = run("other-"+tenant, APP, "RUNNING", 2);
                turn(session("other-"+tenant, APP, 2), 1, other);
                call(other, 1, "write", "EXECUTING", false, CONTRACT);
                turn(session(tenant,"elsewhere",2),1,run(tenant,"elsewhere","RUNNING",2));

                String observed = response();
                var rows = Json.read(observed).path("data").path("versions");
                assertThat(rows.size()).isEqualTo(3);
                assertThat(rows.get(0).toString()).contains("\"versionNo\":1", "\"activeSessions\":0", "\"pendingWrites\":0");
                assertThat(rows.get(1).toString()).contains("\"versionNo\":2", "\"activeSessions\":2", "\"pendingWrites\":2");
                assertThat(rows.get(2).path("pendingWrites").isNull()).isTrue();
                assertThat(observed).doesNotContain(active,tenant,CONTRACT,"skillCode","principalId");
                String fixturePath=System.getenv("VERSION_IMPACT_BROWSER_FIXTURE");
                if (fixturePath != null) Files.writeString(Path.of(fixturePath), observed);

                var legacySession = session(tenant, APP, 0);
                db.update("insert into engine.chat_turn(session_id,turn_no,request_id,inputs) values(?,1,'unlinked','{}')", legacySession);
                call(run(tenant, APP, "CANCELLED", 0), 1, "write", "UNKNOWN", false, CONTRACT);
                for (var row : Json.read(response()).path("data").path("versions")) {
                    assertThat(row.path("activeSessions").isNull()).isTrue();
                    assertThat(row.path("pendingWrites").isNull()).isTrue();
                }
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                SecurityContextHolder.clearContext();
            }
        });
    }

    private String response() throws Exception {
        var jwt = Jwt.withTokenValue("fixture").header("alg","HS256").subject("builder").claim("tenant_id", tenant)
                .claim("roles", List.of("EDITOR")).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        var mvc=MockMvcBuilders.standaloneSetup(new VersionImpactController(db)).build();
        return mvc.perform(get("/admin/apps/"+APP+"/version-impact")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private String session(String owner, String app, int version) {
        String id = "s_"+UUID.randomUUID();
        db.update("insert into engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot) values(?,?,'owner',?,?::jsonb)",
                id,owner,app,version==0?"{}":Json.write(Map.of("versionNo",version)));
        return id;
    }

    private long run(String owner, String app, String status, int version) {
        var tools = List.of(tool("write",false),tool("read",true));
        var snapshot = Json.object();
        if(version>0) snapshot.put("versionNo",version);
        snapshot.set("config",Json.read(Json.write(Map.of("tools",tools))));
        return db.queryForObject("""
                insert into engine.run(public_id,tenant_id,principal_id,app_code,app_version_id,trigger_type,status,
                    input_ref,version_refs,guard_ctx,budget,snapshot,inputs)
                values(?,?,'owner',?,42,'CHAT',?,'test','{}','{}','{}',?::jsonb,'{}') returning id
                """,Long.class,"r_"+UUID.randomUUID(),owner,app,status,snapshot.toString());
    }

    private Map<String,Object> tool(String code, boolean readonly) {
        return Map.of("code",code,"skillVersionId",42,"contractDigest",CONTRACT,
                "execution",Map.of("readonly",readonly,"sideEffect",!readonly));
    }

    private void turn(String session, int seq, long run) {
        db.update("""
                insert into engine.chat_turn(session_id,turn_no,request_id,inputs,run_public_id)
                select ?,?,?,'{}',public_id from engine.run where id=?
                """, session,seq,"request-"+seq,run);
    }

    private void call(long run, int seq, String code, String status, boolean mock, String digest) {
        long node=db.queryForObject("""
                insert into engine.node_instance(run_id,node_def_id,step_seq,node_type,status,definition)
                values(?,?,?,'AGENT','RUNNING','{}') returning id
                """,Long.class,run,"node"+seq,seq);
        long attempt=db.queryForObject("""
                insert into engine.attempt(node_instance_id,attempt_no,status,idempotency_key,request_snapshot_ref,request_snapshot)
                values(?,1,'RUNNING',?,'test','{}') returning id
                """,Long.class,node,Digest.sha256(UUID.randomUUID().toString()));
        db.update("""
                insert into engine.tool_call(run_id,node_instance_id,call_seq,skill_version_id,args_digest,idempotency_key,
                    status,is_mock,skill_code,args,attempt_id,skill_contract_sha256) values(?,?,?,42,?,?,?,?,?,'{}',?,?)
                """,run,node,seq,CONTRACT,Digest.sha256(UUID.randomUUID().toString()),status,mock,code,attempt,digest);
    }
}
