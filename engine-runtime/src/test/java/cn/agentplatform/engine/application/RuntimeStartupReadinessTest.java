package cn.agentplatform.engine.application;

import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityProperties;
import cn.agentplatform.engine.infra.EngineTestDatabase;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "ENGINE_PG_TEST", matches = "true")
@EnabledIfEnvironmentVariable(named = "AGENT_SECRET_IAM_ENGINE_CLIENT", matches = ".+")
class RuntimeStartupReadinessTest {
    @Test
    void aRequiredDependencyKeepsTheAdmissionGateClosedUntilItRecovers() throws Exception {
        var dependencyUp = new AtomicBoolean(false);
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            int status = exchange.getRequestURI().getPath().equals("/skill-health") && !dependencyUp.get()
                    ? 503 : 200;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        http.start();
        String origin = "http://127.0.0.1:" + http.getAddress().getPort();
        var authority = new AuthorityProperties("iam", "engine", null,
                new AuthorityProperties.Authority(origin, origin + "/jwks", origin, origin,
                        "engine", "env:AGENT_SECRET_IAM_ENGINE_CLIENT", "RS256", "urn:agent-platform:service:engine",
                        60, 5, 1000, 2000),
                null, null, null, false, null);
        var database = new JdbcTemplate(new DriverManagerDataSource(
                EngineTestDatabase.url(), EngineTestDatabase.user(), EngineTestDatabase.password()));
        var readiness = new RuntimeStartupReadiness(database, authority, true, origin, origin, origin, origin,
                origin + "/app-health", origin + "/skill-health", origin + "/model-health");
        try {
            readiness.refresh();
            assertEquals(503, assertThrows(PlatformException.class, readiness::requireReady).status());
            assertTrue(readiness.current().stream().anyMatch(item -> item.ref().startsWith("skill-registry")
                    && "STARTUP".equals(item.stage()) && "CONNECTION_FAILED".equals(item.status())));
            dependencyUp.set(true);
            readiness.refresh();
            assertDoesNotThrow(readiness::requireReady);
        } finally {
            readiness.close();
            http.stop(0);
        }
    }
}
