package cn.agentplatform.app.infra;

import cn.agentplatform.app.application.AppLifecycleService;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "PLAN_IMPORT_PG_URL", matches = ".+")
class PlanImportPersistenceTest {
    @Test
    void storesImportReceiptsWhenUpgradingADatabaseWithTheDemoMigration() {
        var source = new DriverManagerDataSource(System.getenv("PLAN_IMPORT_PG_URL"), "agent_v12", "");
        var db = new JdbcTemplate(source);
        var flyway = Flyway.configure().dataSource(source).schemas("app").defaultSchema("app")
                .outOfOrder(true).locations("classpath:db/migration").load();
        flyway.migrate();
        assertNotNull(db.queryForObject("select to_regclass('app.plan_import_receipt')::text", String.class));
        assertNotNull(db.queryForObject("""
                select column_name from information_schema.columns
                where table_schema='app' and table_name='app_draft' and column_name='plan_import_source'
                """, String.class));
    }

    @Test
    void concurrentReplayWritesOneRevisionAndKeepsItsOriginalReceiptAfterEdits() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("PLAN_IMPORT_PG_URL"), "agent_v12", "");
        Flyway.configure().dataSource(source).schemas("app").defaultSchema("app")
                .outOfOrder(true).locations("classpath:db/migration").load().migrate();
        var db = new JdbcTemplate(source);
        String tenant = "plan-import-" + UUID.randomUUID();
        String code = "target-flow";
        db.update("insert into app.application(tenant_id,code,name,type,created_by) values(?,?,?,'FLOW','builder')",
                tenant, code, code);
        db.update("""
                insert into app.app_draft(tenant_id,app_id,app_code)
                select tenant_id,id,code from app.application where tenant_id=? and code=?
                """, tenant, code);
        var service = new AppLifecycleService(db, new DataSourceTransactionManager(source), new AppLifecycleService.Port() {
            @Override
            public Map<String, Object> load(String appCode, boolean lock) {
                return db.queryForObject("""
                        select a.type,a.status,d.draft_rev,d.definition::text from app.application a
                        join app.app_draft d on a.tenant_id=d.tenant_id and a.code=d.app_code
                        where a.tenant_id=? and a.code=? for update of d
                        """, (row, index) -> Map.of("type", row.getString("type"), "status", row.getString("status"),
                        "draftRev", row.getLong("draft_rev"), "definition", Json.read(row.getString("definition"))),
                        tenant, appCode);
            }

            @Override public Map<String, Object> reload(String appCode) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> version(String appCode, int version) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> templateConfig(Map<String, Object> config) { return config; }
            @Override public void assertCapabilitySource(Map<String, Object> app) {}
        });
        var payload = Json.object();
        payload.put("requestId", "shared").put("planId", "source-plan").put("revision", 1)
                .put("digest", "a".repeat(64)).put("draftBaselineRev", 1).put("sourceDigestMatches", true);
        payload.set("validation", Json.tree(Map.of("ok", true, "issues", List.of())));
        payload.set("nodeMapping", Json.tree(Map.of("nodes", List.of(), "edges", List.of())));
        payload.set("definition", Json.read("""
                {"definitionVersion":"1.0","trigger":"TASK","entry":"s","inputs":[],"outputs":[],
                  "nodes":[{"id":"s","type":"START"},{"id":"e","type":"END"}],"edges":[{"from":"s","to":"e"}],
                  "joins":[],"executionRules":{"parallel":false,"maxParallel":1,"cyclesForbidden":true}}
                """));
        var gate = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<com.fasterxml.jackson.databind.JsonNode> importRequest = () -> {
                authenticate(tenant);
                try {
                    gate.await(5, TimeUnit.SECONDS);
                    return service.importPlan(code, payload);
                } finally {
                    SecurityContextHolder.clearContext();
                }
            };
            var first = workers.submit(importRequest);
            var second = workers.submit(importRequest);
            gate.countDown();
            var receipt = first.get(10, TimeUnit.SECONDS);
            assertEquals(receipt, second.get(10, TimeUnit.SECONDS));
            assertEquals(2, receipt.path("draftRev").asInt());
            db.update("update app.app_draft set draft_rev=3 where tenant_id=? and app_code=?", tenant, code);
            authenticate(tenant);
            assertEquals(receipt, service.importPlan(code, payload));
            assertEquals("REQUEST_REPLAY", assertThrows(PlatformException.class,
                    () -> service.importPlan(code, payload.deepCopy().put("revision", 2))).code());
            assertEquals("DRAFT_CONFLICT", assertThrows(PlatformException.class,
                    () -> service.importPlan(code, payload.deepCopy().put("requestId", "new"))).code());
            assertEquals(1L, db.queryForObject("select count(*) from app.plan_import_receipt where tenant_id=?", Long.class, tenant));
            assertEquals(1L, db.queryForObject("select count(*) from app.lifecycle_log where tenant_id=? and action='PLAN_IMPORT'", Long.class, tenant));
        } finally {
            SecurityContextHolder.clearContext();
            db.update("delete from app.app_draft where tenant_id=?", tenant);
            db.update("delete from app.application where tenant_id=?", tenant);
            db.update("delete from app.lifecycle_log where tenant_id=?", tenant);
        }
    }

    private static void authenticate(String tenant) {
        var jwt = Jwt.withTokenValue("plan-import-fixture").header("alg", "HS256").subject("builder")
                .claim("tenant_id", tenant).claim("roles", List.of("BUILDER")).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }
}
