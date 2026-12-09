package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.DelegationRef;
import cn.agentplatform.common.authority.OperationBinding;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.common.authority.VerifiedAuthority;
import java.time.Instant;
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
                    .isInstanceOfSatisfying(cn.agentplatform.common.PlatformException.class,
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
    void approvedConnectionWritesRequireTheTenantGlobalAdminGrant() {
        var admin = new Actor(TENANT, "ADMIN", Set.of(), Map.of());
        var builder = new Actor(TENANT, "BUILDER", Set.of("ADMIN"), Map.of());
        assertThat(access.scope(builder, "integration.manage").all()).isTrue();
        for (var template : Set.of("/admin/connection-profiles", "/admin/environment-bindings/{bindingId}/approve",
                "/admin/apps/{code}/experiences", "/admin/integration-profiles/{profileId}/approve",
                "/admin/config-releases/{releaseId}/activate")) {
            access.requireBuildWrite(admin, "POST", template);
            assertThatThrownBy(() -> access.requireBuildWrite(builder, "POST", template))
                    .isInstanceOfSatisfying(cn.agentplatform.common.PlatformException.class,
                            failure -> assertThat(failure.status()).isEqualTo(403));
        }
    }

    @Test
    void connectionReceiverUsesTheCurrentTenantGrantAndExactPortalAction() {
        var entry = new PlatformAccessService(db);
        org.springframework.test.util.ReflectionTestUtils.setField(entry, "securityMode", "iam");
        var actor = new Actor(TENANT, "ADMIN", Set.of("EDITOR"), Map.of());
        var route = "/admin/connection-profiles";
        try (var ignored = AuthorityContext.bind(profileWriteProof(actor, route))) {
            entry.requireConnectionProfileWrite(actor, route);
            assertThatThrownBy(() -> entry.requireConnectionProfileWrite(actor, "/admin/environment-bindings"))
                    .isInstanceOfSatisfying(cn.agentplatform.common.PlatformException.class,
                            failure -> assertThat(failure.code()).isEqualTo("SYS-AUTH-403"));
        }
        var builder = new Actor(TENANT, "BUILDER", Set.of("ADMIN"), Map.of());
        try (var ignored = AuthorityContext.bind(profileWriteProof(builder, route))) {
            assertThatThrownBy(() -> entry.requireConnectionProfileWrite(builder, route))
                    .isInstanceOfSatisfying(cn.agentplatform.common.PlatformException.class,
                            failure -> assertThat(failure.code()).isEqualTo("PLATFORM_CAPABILITY_DENIED"));
        }
    }

    private static VerifiedAuthority profileWriteProof(Actor actor, String route) {
        var subject = new SubjectKey(actor.tenantId(), actor.principalId());
        var call = PlatformBuildRoutes.call(new ServiceRoutePolicy(), "POST", route, subject);
        var now = Instant.now();
        var grant = new DelegationRef("profile-grant", subject, now.plusSeconds(45));
        var operation = new OperationBinding("profile-operation", "PORTAL", "PORTAL", now,
                now.plusSeconds(30), grant.value(), subject, call.resource(), call.resource().versionDigest());
        return new VerifiedAuthority(actor, "gateway", call, grant, "v1", now, now.plusSeconds(10), "decision", operation);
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

    private static PlatformAccessService.SessionAccess session(String principal) {
        return access.session(new Actor(TENANT, principal, Set.of(), Map.of()));
    }
}
