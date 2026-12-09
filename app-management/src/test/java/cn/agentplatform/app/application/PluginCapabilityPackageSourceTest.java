package cn.agentplatform.app.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.app.api.PluginCapabilityPackageSourceController;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.PluginResourceRoutes;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import cn.agentplatform.common.authority.ServiceAuthorization;
import cn.agentplatform.common.authority.WorkloadAuthority;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

@EnabledIfEnvironmentVariable(named = "AGENT_DB_PASSWORD", matches = ".+")
class PluginCapabilityPackageSourceTest {
    private static JdbcTemplate db;

    @BeforeAll
    static void migrateDedicatedDatabase() {
        String base = "jdbc:postgresql://127.0.0.1:" + System.getenv().getOrDefault("AGENT_PLUGIN_TEST_DB_PORT", "25432") + "/";
        String password = System.getenv("AGENT_DB_PASSWORD");
        String name = "agent_platform_r57_pkg_test";
        var control = new JdbcTemplate(new DriverManagerDataSource(base + "postgres", "agent_v12", password));
        if (control.queryForObject("select count(*) from pg_database where datname=?", Integer.class, name) == 0)
            control.execute("create database " + name);
        var source = new DriverManagerDataSource(base + name, "agent_v12", password);
        Flyway.configure().dataSource(source).schemas("app").defaultSchema("app")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        db = new JdbcTemplate(source);
    }

    @Test
    void assetReadsUsePlatformRoleAndRequestedWorkspaceInsteadOfJwtRoles() {
        String tenant = "r57-" + UUID.randomUUID();
        db.update("""
                insert into app.platform_user_role(tenant_id,subject,platform_role,app_scope,granted_by)
                values(?, 'scoped-builder', 'BUILDER', '["workspace-a"]'::jsonb, 'fixture'),
                      (?, 'global-admin', 'ADMIN', '[]'::jsonb, 'fixture'),
                      (?, 'global-operator', 'OPERATOR', '[]'::jsonb, 'fixture')
                """, tenant, tenant, tenant);
        var access = new PlatformAccessService(db);
        for (String path : List.of("/admin/plugins", "/admin/plugins/{versionId}/grants", "/admin/mcp-connections/{id}/tools")) {
            var route = ConsoleReadRoutes.requireTemplate(path);
            var builder = new Actor(tenant, "scoped-builder", Set.of("ADMIN"), Map.of());
            assertDoesNotThrow(() -> access.requireConsoleRead(builder, route, "workspace-a"));
            assertEquals(403, assertThrows(PlatformException.class, () -> access.requireConsoleRead(builder, route, "workspace-b")).status());
            assertEquals(403, assertThrows(PlatformException.class, () -> access.requireConsoleRead(builder, route, null)).status());
            var operator = new Actor(tenant, "global-operator", Set.of("ADMIN"), Map.of());
            assertDoesNotThrow(() -> access.requireConsoleRead(operator, route, "workspace-b"));
            assertEquals(403, assertThrows(PlatformException.class, () -> access.requireConsoleRead(operator, route, null)).status());
            var admin = new Actor(tenant, "global-admin", Set.of("USER"), Map.of());
            assertDoesNotThrow(() -> access.requireConsoleRead(admin, route, null));
        }
    }

    @Test
    void resolvesOnlyTheSignedTenantAndFixedVersionWithoutDisclosingPackageConfiguration() {
        String tenant = "r57-" + UUID.randomUUID();
        String other = tenant + "-other";
        insert(tenant, "1.0.0", "original", true);
        insert(tenant, "2.0.0", "newver", false);
        insert(other, "1.0.0", "different", true);
        var controller = new PluginCapabilityPackageSourceController(new PluginCapabilityPackageSources(db));
        var request = proof("skill", tenant, "1.0.0");
        var result = Json.tree(controller.read("fixture-pkg", "1.0.0", tenant, request)).path("data");
        assertEquals("1.0.0", result.path("version").asText());
        assertEquals("original", result.path("bindings").get(0).path("skillCode").asText());
        assertFalse(result.has("resolvedMapping"));
        assertFalse(result.has("declaration"));
        assertFalse(result.toString().contains("private-config"));
        assertEquals(403, assertThrows(PlatformException.class,
                () -> controller.read("fixture-pkg", "1.0.0", other, request)).status());
        assertEquals(403, assertThrows(PlatformException.class,
                () -> controller.read("fixture-pkg", "2.0.0", tenant, request)).status());
        assertEquals(403, assertThrows(PlatformException.class,
                () -> controller.read("fixture-pkg", "1.0.0", tenant, proof("gateway", tenant, "1.0.0"))).status());
        assertEquals("CAPABILITY_BINDING_REQUIRED", assertThrows(PlatformException.class,
                () -> controller.read("fixture-pkg", "2.0.0", tenant, proof("skill", tenant, "2.0.0"))).code());
    }

    private static MockHttpServletRequest proof(String caller, String tenant, String version) {
        var request = new MockHttpServletRequest();
        var now = Instant.now();
        request.setAttribute(ServiceAuthorization.class.getName() + ".workload",
                new WorkloadAuthority(caller, PluginResourceRoutes.packageSource(tenant, "fixture-pkg", version),
                        "fixture-decision", now, now.plusSeconds(30)));
        return request;
    }

    private static void insert(String tenant, String version, String skill, boolean bound) {
        db.update("""
                insert into app.capability_package_version(tenant_id, package_id, package_version, package_sha256,
                  declaration, software_id, binding_status, created_by)
                values(?, 'fixture-pkg', ?, ?, '{"hidden":"private-config"}'::jsonb, 'fixture-software', 'UNRESOLVED', 'fixture')
                """, tenant, version, "b".repeat(64));
        if (!bound) return;
        var bindings = Map.of("bindings", List.of(Map.of("skillCode", skill, "version", 1, "sha256", "a".repeat(64))),
                "sourcePrivate", "private-config");
        db.update("""
                update app.capability_package_version set binding_status='RESOLVED',request_plan_sha256=?,
                  resolved_mapping=?::jsonb,resolved_by='fixture',resolved_at=now()
                  where tenant_id=? and package_id='fixture-pkg' and package_version=?
                """, "c".repeat(64), Json.write(bindings), tenant, version);
    }
}
