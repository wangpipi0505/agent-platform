package cn.agentplatform.common.authority;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PlatformBuildRoutesTest {
    @Test
    void workspaceReadsUseRegisteredApplicationRoutes() {
        var routes = new ServiceRoutePolicy();
        var subject = new SubjectKey("tenant", "editor");
        assertThat(PlatformBuildRoutes.template("GET", "/admin/apps/example/manifest"))
                .isEqualTo("/admin/apps/{code}/manifest");
        assertThat(PlatformBuildRoutes.template("GET", "/admin/apps/example/manifests"))
                .isEqualTo("/admin/apps/{code}/manifests");
        var rules = PlatformBuildRoutes.template("GET", "/admin/apps/example/rules");
        assertThat(rules).isEqualTo("/admin/apps/{code}/rules");
        assertThat(PlatformBuildRoutes.call(routes, "GET", rules, subject).target()).isEqualTo("app");
        assertThat(PlatformBuildRoutes.template("GET", "/admin/apps/example/manifest/extra")).isNull();
        assertThat(PlatformBuildRoutes.template("POST", "/admin/apps/example/rules")).isNull();
    }

    @Test
    void integrationCredentialManagementStaysOnTheAppBuildSurface() {
        var issue = PlatformBuildRoutes.template("POST", "/admin/apps/example/integration/credentials");
        assertThat(issue).isEqualTo("/admin/apps/{code}/integration/credentials");
        assertThat(PlatformBuildRoutes.call(new ServiceRoutePolicy(), "POST", issue,
                new SubjectKey("a", "user")).target()).isEqualTo("app");
        assertThat(PlatformBuildRoutes.template("POST", "/v1/apps/example/integration/credentials")).isNull();
    }

    @Test
    void integrationMetadataUsesASeparateCredentialBoundRoute() {
        assertThat(IntegrationRuntimeRoutes.metadata("GET", "/v1/apps/example/input-schema")).isTrue();
        assertThat(IntegrationRuntimeRoutes.metadata("GET", "/admin/apps/example/input-schema")).isFalse();
        assertThat(IntegrationRuntimeRoutes.metadata("POST", "/v1/apps/example/input-schema")).isFalse();
        var call = IntegrationRuntimeRoutes.call(new ServiceRoutePolicy(), "GET", "/v1/apps/example/input-schema");
        assertThat(call.resource()).isEqualTo(IntegrationRuntimeRoutes.application("example"));
    }

    @Test
    void auditCapabilityDoesNotOpenApprovals() {
        var template = PlatformBuildRoutes.template("GET", "/admin/audit");
        assertThat(template).isEqualTo("/admin/{kind:approvals|audit}");
        assertThat(PlatformBuildRoutes.requiredCapability("GET", template)).isEqualTo("audit.read");
        assertThat(PlatformBuildRoutes.call(new ServiceRoutePolicy(), "GET", template,
                new SubjectKey("a", "user")).target()).isEqualTo("monitor");
        assertThat(PlatformBuildRoutes.template("GET", "/admin/approvals")).isNull();
    }

    @Test
    void skillAndPluginManagementUseExactPortalRoutes() {
        assertRoute("GET", "/admin/skills/semantic-catalog", "/admin/skills/semantic-catalog", "skill.manage");
        assertRoute("PUT", "/admin/skills/weather/draft", "/admin/skills/{code}/draft", "skill.manage");
        assertRoute("POST", "/admin/skills/weather/versions/1/service-probe",
                "/admin/skills/{code}/versions/{version}/service-probe", "skill.manage");
        assertRoute("POST", "/admin/plugins/7/grants", "/admin/plugins/{versionId}/grants", "plugin.manage");
        assertRoute("POST", "/admin/mcp-connections/prod/tools/review",
                "/admin/mcp-connections/{id}/tools/review", "plugin.manage");
        assertThat(PlatformBuildRoutes.template("DELETE", "/admin/skills/fixture")).isNull();
        assertThat(PlatformBuildRoutes.template("POST", "/admin/skills/fixture/purge")).isNull();
        assertThat(PlatformBuildRoutes.template("POST", "/admin/plugins/0/grants")).isNull();
    }

    @Test
    void approvedConnectionMutationsBindExactAdminRoutes() {
        var routes = new ServiceRoutePolicy();
        var subject = new SubjectKey("tenant", "admin");
        for (var route : java.util.Map.of(
                "/admin/connection-profiles", "/admin/connection-profiles",
                "/admin/connection-profiles/x91/approve", "/admin/connection-profiles/{profileId}/approve",
                "/admin/connection-profiles/x91/versions/2/grants", "/admin/connection-profiles/{profileId}/versions/{profileRev}/grants",
                "/admin/connection-profiles/x91/versions/2/grants/5/revoke", "/admin/connection-profiles/{profileId}/versions/{profileRev}/grants/{grantId}/revoke",
                "/admin/environment-bindings", "/admin/environment-bindings",
                "/admin/environment-bindings/x91/approve", "/admin/environment-bindings/{bindingId}/approve").entrySet()) {
            assertThat(PlatformBuildRoutes.template("POST", route.getKey())).isEqualTo(route.getValue());
            assertThat(PlatformBuildRoutes.auditedCapability("POST", route.getValue())).isEqualTo("integration.manage");
            assertThat(PlatformBuildRoutes.requiresGlobalAdmin("POST", route.getValue())).isTrue();
            assertThat(PlatformBuildRoutes.call(routes, "POST", route.getValue(), subject).target()).isEqualTo("app");
        }
        assertThat(PlatformBuildRoutes.template("POST", "/admin/connection-profiles/x91/versions/0/grants")).isNull();
        assertThat(PlatformBuildRoutes.template("POST", "/admin/environment-bindings/x91/approve/extra")).isNull();
        assertThat(PlatformBuildRoutes.template("PUT", "/admin/environment-bindings/x91/approve")).isNull();
    }

    @Test
    void integrationReleaseMutationsUseExactGlobalAdminRoutes() {
        var routes = new ServiceRoutePolicy();
        var subject = new SubjectKey("tenant", "admin");
        for (var entry : java.util.Map.of(
                "/admin/apps/example/experiences", "/admin/apps/{code}/experiences",
                "/admin/apps/example/experiences/approve", "/admin/apps/{code}/experiences/approve",
                "/admin/integration-profiles", "/admin/integration-profiles",
                "/admin/integration-profiles/demo/approve", "/admin/integration-profiles/{profileId}/approve",
                "/admin/config-releases", "/admin/config-releases",
                "/admin/config-releases/demo/validate", "/admin/config-releases/{releaseId}/validate",
                "/admin/config-releases/demo/approve", "/admin/config-releases/{releaseId}/approve",
                "/admin/config-releases/demo/activate", "/admin/config-releases/{releaseId}/activate").entrySet()) {
            assertThat(PlatformBuildRoutes.template("POST", entry.getKey())).isEqualTo(entry.getValue());
            assertThat(PlatformBuildRoutes.requiresGlobalAdmin("POST", entry.getValue())).isTrue();
            assertThat(PlatformBuildRoutes.call(routes, "POST", entry.getValue(), subject).target()).isEqualTo("app");
            assertThat(PlatformBuildRoutes.template("PUT", entry.getKey())).isNull();
        }
        assertThat(PlatformBuildRoutes.template("POST", "/admin/config-releases/demo/activate/extra")).isNull();
    }

    @Test
    void mcpProfileResolutionOnlyFollowsARegistryOperationWithTheSameSubject() {
        var subject = new SubjectKey("tenant", "admin");
        var call = new ServiceCall("app", PlatformBuildRoutes.MCP_PROFILE_RESOLVE, PlatformBuildRoutes.resource(subject));
        var action = "proxy.skill.post.McpConnectionController.discover";
        assertThat(PlatformBuildRoutes.permitsMcpProfileResolve("skill", action, call, subject)).isTrue();
        assertThat(PlatformBuildRoutes.permitsMcpProfileResolve("model", action, call, subject)).isFalse();
        assertThat(PlatformBuildRoutes.permitsMcpProfileResolve("skill", "proxy.skill.post.SkillController.create", call, subject)).isFalse();
        assertThat(PlatformBuildRoutes.permitsMcpProfileResolve("skill", action, call, new SubjectKey("other", "admin"))).isFalse();
    }

    @Test
    void draftGenerationRequiresTheAuditedBuildCapabilityOnAnExactModelRoute() {
        var template = PlatformBuildRoutes.PROMPT_DRAFT_GENERATE;
        var subject = new SubjectKey("tenant", "builder");
        assertThat(PlatformBuildRoutes.template("POST", template)).isEqualTo(template);
        assertThat(PlatformBuildRoutes.template("GET", template)).isNull();
        assertThat(PlatformBuildRoutes.template("POST", template + "/extra")).isNull();
        assertThat(PlatformBuildRoutes.auditedCapability("POST", template)).isEqualTo("agent.build");
        var call = PlatformBuildRoutes.call(new ServiceRoutePolicy(), "POST", template, subject);
        assertThat(call.target()).isEqualTo("model");
        assertThat(call.resource()).isEqualTo(PlatformBuildRoutes.resource(subject));
    }

    private static void assertRoute(String method, String path, String template, String capability) {
        assertThat(PlatformBuildRoutes.template(method, path)).isEqualTo(template);
        assertThat(PlatformBuildRoutes.requiredCapability(method, template)).isEqualTo(capability);
        var call = PlatformBuildRoutes.call(new ServiceRoutePolicy(), method, template, new SubjectKey("a", "user"));
        assertThat(call.target()).isEqualTo("skill");
    }
}
