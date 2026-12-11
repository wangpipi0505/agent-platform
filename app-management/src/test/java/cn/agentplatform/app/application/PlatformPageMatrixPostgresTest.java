package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.TraceContextFilter;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import java.util.Map;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "R56_ISOLATED_DB", matches = "true")
class PlatformPageMatrixPostgresTest {
    private static final String TENANT = "matrix-test";
    private static JdbcTemplate db;
    private static PlatformAccessService access;

    @BeforeAll
    static void prepare() {
        var ds = new DriverManagerDataSource(TestDatabase.url(), TestDatabase.user(), TestDatabase.password());
        Flyway.configure().dataSource(ds).schemas("app").defaultSchema("app")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        db = new JdbcTemplate(ds);
        access = new PlatformAccessService(db);
        for (String role : Set.of("ADMIN", "BUILDER", "OPERATOR", "USER")) {
            db.update("""
                    insert into app.platform_user_role(tenant_id,subject,platform_role,granted_by)
                    values (?,?,?,'fixture')
                    """, TENANT, role, role);
        }
    }

    @Test
    void projectsTheExactRolePagesAndLeavesTheAssistantGrantAvailable() {
        assertThat(session("ADMIN").pages()).hasSize(28);
        assertThat(session("BUILDER").pages()).containsExactlyInAnyOrder(
                "/apps", "/apps/:code/:tabMatch(.*)*", "/apps/:code/records/:runId",
                "/runs", "/runs/:runId", "/plans/:planId", "/sessions/:sessionId",
                "/skills", "/skills/:code", "/model/prompt-templates", "/assets/rules",
                "/integration/console", "/integration/semantic-bindings", "/approvals", "/evaluations");
        assertThat(session("OPERATOR").pages()).containsExactlyInAnyOrder(
                "/operations", "/runs", "/runs/:runId", "/plans/:planId", "/sessions/:sessionId",
                "/services", "/tasks", "/approvals", "/statistics", "/audit");
        assertThat(session("USER").pages()).isEmpty();
        assertThat(session("USER").viewScope().all()).isTrue();
        assertThat(session("ADMIN").capabilities()).contains("release.authorize");
        assertThat(session("BUILDER").capabilities()).doesNotContain("release.authorize");
    }

    @Test
    void mergesRolesOnlyWithinTheirVerifiedTenantAndDoesNotExpandAnApplicationGrant() {
        db.update("""
                insert into app.platform_user_role(tenant_id,subject,platform_role,app_scope,granted_by)
                values (?,'multi','USER','[]','fixture'),
                       (?,'multi','BUILDER','["public-example"]','fixture'),
                       ('other-tenant','multi','ADMIN','[]','fixture')
                """, TENANT, TENANT);
        var projection = session("multi");
        assertThat(projection.pages()).contains("/apps", "/apps/:code/:tabMatch(.*)*");
        assertThat(projection.pages()).doesNotContain("/skills", "/system", "/operations");
        assertThat(access.scope(new Actor(TENANT, "multi", Set.of(), Map.of()), "agent.build").codes())
                .containsExactly("public-example");

        var viewer = new Actor(TENANT, "OPERATOR", Set.of("ADMIN"), Map.of());
        for (var template : Set.of("/admin/skills", "/admin/model-providers")) {
            assertThatThrownBy(() -> access.requireBuildWrite(viewer, "POST", template))
                    .isInstanceOfSatisfying(PlatformException.class,
                            failure -> assertThat(failure.status()).isEqualTo(403));
        }
        access.requireBuildWrite(new Actor(TENANT, "ADMIN", Set.of(), Map.of()), "POST", "/admin/skills");
        assertThat(db.queryForList("""
                select route_template from app.platform_access_denial
                where tenant_id=? and principal_id=? and method='POST' and outcome='DENIED'
                """, String.class, TENANT, "OPERATOR"))
                .containsExactlyInAnyOrder("/admin/skills", "/admin/model-providers");
    }

    @Test
    void consoleReadsUseTheSameGrantForPageAndApplicationAndAuditDenial() {
        db.update("""
                insert into app.platform_user_role(tenant_id,subject,platform_role,app_scope,granted_by)
                values (?,'reader','USER','[]','fixture'),
                       (?,'reader','BUILDER','["public-example"]','fixture'),
                       ('other-tenant','reader','ADMIN','[]','fixture')
                """, TENANT, TENANT);
        var actor = new Actor(TENANT, "reader", Set.of("ADMIN"), Map.of());
        var runs = ConsoleReadRoutes.match("GET", "/admin/runs/page");
        access.requireConsoleRead(actor, runs, "public-example");
        assertThatThrownBy(() -> access.requireConsoleRead(actor, runs, null)).hasMessageContaining("平台授权");
        assertThatThrownBy(() -> access.requireConsoleRead(actor, runs, "private-app")).hasMessageContaining("平台授权");
        var system = ConsoleReadRoutes.match("GET", "/admin/system/status");
        assertThatThrownBy(() -> access.requireConsoleRead(actor, system, null)).hasMessageContaining("平台授权");
        assertThat(db.queryForList("""
                select route_template from app.platform_access_denial
                where tenant_id=? and principal_id='reader' and method='GET'
                """, String.class, TENANT)).containsExactlyInAnyOrder(
                "/admin/runs/page", "/admin/runs/page", "/admin/system/status");
    }

    @Test
    void deniedWritesDeepLinksAndOutOfScopeReadsEachLeaveOneCorrelatedAuditRow() {
        db.update("""
                insert into app.platform_user_role(tenant_id,subject,platform_role,app_scope,granted_by)
                values (?,'limited','BUILDER','["owned"]','fixture')
                """, TENANT);
        var user = new Actor(TENANT, "USER", Set.of(), Map.of());
        var operator = new Actor(TENANT, "OPERATOR", Set.of(), Map.of());
        var builder = new Actor(TENANT, "limited", Set.of(), Map.of());
        var system = ConsoleReadRoutes.requireTemplate("/admin/system/status");
        var runs = ConsoleReadRoutes.requireTemplate("/admin/runs/page");

        // 同一主体和路由只改变应用范围，确保拒绝来自范围限制。
        access.requireConsoleRead(builder, runs, "owned");
        assertThat(session("OPERATOR").pages()).doesNotContain("/system");
        assertAuditedDenial(user, "POST", "/admin/model-entries",
                () -> access.requireBuildWrite(user, "POST", "/admin/model-entries"));
        assertAuditedDenial(operator, "GET", system.template(),
                () -> access.requireConsoleRead(operator, system, null));
        assertAuditedDenial(builder, "GET", runs.template(),
                () -> access.requireConsoleRead(builder, runs, "outside"));
    }

    private static void assertAuditedDenial(Actor actor, String method, String route, Runnable action) {
        try (var ignored = TraceContextFilter.bind(null)) {
            assertThatThrownBy(action::run).isInstanceOfSatisfying(PlatformException.class, error -> {
                assertThat(error.status()).isEqualTo(403);
                assertThat(error.code()).isEqualTo("PLATFORM_CAPABILITY_DENIED");
            });
            assertThat(db.queryForObject("""
                    select count(*) from app.platform_access_denial
                    where tenant_id=? and principal_id=? and method=? and route_template=?
                      and trace_id=? and outcome='DENIED'
                    """, Integer.class, actor.tenantId(), actor.principalId(), method, route,
                    TraceContextFilter.current())).isEqualTo(1);
        }
    }

    private static PlatformAccessService.SessionAccess session(String principal) {
        return access.session(new Actor(TENANT, principal, Set.of(), Map.of()));
    }
}
