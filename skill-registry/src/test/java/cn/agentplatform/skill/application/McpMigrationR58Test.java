package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Map;
import java.util.UUID;
import java.nio.file.Files;
import java.nio.file.Path;

/** Upgrade a V322 fixture in the dedicated local test database. */
@EnabledIfEnvironmentVariable(named = "AGENT_R58_TEST_JDBC",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:25459/agent_platform_r58_test")
class McpMigrationR58Test {
    @TempDir Path oldMigrations;

    @Test
    void upgradesExistingV901WithBusinessMigrationsOutOfOrder() throws Exception {
        var isolated = new DriverManagerDataSource(System.getenv("AGENT_R58_TEST_JDBC"), "agent_v12", "");
        var migrations = Path.of(getClass().getResource("/db/migration/V322__mcp_connections.sql").toURI()).getParent();
        try (var files = Files.list(migrations)) {
            for (Path source : files.filter(file -> file.getFileName().toString().matches("V(30[0-9]|31[0-9]|32[0-2]|901)__.*\\.sql")).toList())
                Files.copy(source, oldMigrations.resolve(source.getFileName()));
        }
        var original = Flyway.configure().dataSource(isolated).schemas("skill").defaultSchema("skill")
                .locations("filesystem:" + oldMigrations).cleanDisabled(false).load();
        original.clean();
        original.migrate();
        assertEquals("901", original.info().current().getVersion().getVersion());
        var upgrade = Flyway.configure().dataSource(isolated).schemas("skill").defaultSchema("skill")
                .locations("classpath:db/migration").outOfOrder(true).load();
        upgrade.migrate();
        var db = new JdbcTemplate(isolated);
        assertEquals(1, db.queryForObject("select count(*) from skill.flyway_schema_history where version='323' and success", Integer.class));
        assertEquals(0, upgrade.migrate().migrationsExecuted);
    }

    @Test
    void preservesLegacyDigestAndBackfillsOnlyKnownConnectionRevision() {
        var isolated = new DriverManagerDataSource(System.getenv("AGENT_R58_TEST_JDBC"), "agent_v12", "");
        var db = new JdbcTemplate(isolated);
        var flyway = Flyway.configure().dataSource(isolated).schemas("skill").defaultSchema("skill")
                .locations("classpath:db/migration").target("322").cleanDisabled(false).load();
        flyway.clean();
        flyway.migrate();

        String tenant = "r58-" + UUID.randomUUID();
        String schema = Json.canonical(Map.of("type", "object"));
        String digest = Digest.sha256(schema);
        db.update("insert into skill.mcp_connection(tenant_id,code,name,transport,base_endpoint,timeout_ms,revision,"
                        + "status,batch_no,issued_batch_no,created_by) values(?,?,?,?,?,?,?,'ACTIVE',2,3,'tester')",
                tenant, "legacy_sse", "Legacy SSE", "SSE_LEGACY", "http://127.0.0.1:12345/sse", 1000, 2);
        db.update("insert into skill.mcp_tool_snapshot(tenant_id,connection_code,connection_revision,batch_no,"
                        + "tool_name,schema,schema_digest) values(?,?,2,2,'legacy',?::jsonb,?)",
                tenant, "legacy_sse", schema, digest);

        var upgrade = Flyway.configure().dataSource(isolated).schemas("skill").defaultSchema("skill")
                .locations("classpath:db/migration").load();
        upgrade.migrate();
        var row = db.queryForMap("select schema_digest, schema_digest_version, output_schema from skill.mcp_tool_snapshot"
                + " where tenant_id=? and connection_code=? and batch_no=2", tenant, "legacy_sse");
        assertEquals(digest, row.get("schema_digest"));
        assertEquals(1, ((Number) row.get("schema_digest_version")).intValue());
        assertNull(row.get("output_schema"));
        assertEquals(2, db.queryForObject("select revision from skill.mcp_connection_revision where tenant_id=? and connection_code=?",
                Integer.class, tenant, "legacy_sse"));
        assertEquals(0, upgrade.migrate().migrationsExecuted);
    }
}
