package cn.agentplatform.common.authority;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PlatformBuildRoutesTest {
    @Test
    void restoringADraftAndReadingAPublishReceiptAreSeparatePortalActions() {
        var routes = new ServiceRoutePolicy();
        var subject = new SubjectKey("tenant", "builder");
        var restore = PlatformBuildRoutes.template("POST", "/admin/apps/example/versions/3/restore");
        assertThat(restore).isEqualTo("/admin/apps/{code}/versions/{versionNo}/restore");
        var lookup = PlatformBuildRoutes.template("GET", "/admin/apps/example/publish/operation");
        assertThat(lookup).isEqualTo("/admin/apps/{code}/publish/operation");
        assertThat(PlatformBuildRoutes.call(routes, "POST", restore, subject).action()).isEqualTo("proxy.app.post.AppController.restoreVersion");
        assertThat(PlatformBuildRoutes.call(routes, "GET", lookup, subject).action()).isEqualTo("proxy.app.get.AppController.publicationOperation");
        assertThat(routes.routes()).filteredOn(r -> restore.equals(r.template()) || lookup.equals(r.template()))
            .hasSize(2).allMatch(r -> "delegated".equals(r.mode()) && !r.integrationAllowed());
        assertThat(PlatformBuildRoutes.template("GET", "/admin/apps/example/versions/3/restore")).isNull();
        assertThat(PlatformBuildRoutes.template("POST", "/admin/apps/example/versions/0/restore")).isNull();
        assertThat(PlatformBuildRoutes.template("POST", "/admin/apps/example/publish/operation")).isNull();
    }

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

    @Test
    void onlyRegisteredConnectionWritesReachTheAdministratorGate() {
        var routes = new ServiceRoutePolicy();
        var subject = new SubjectKey("local", "operator");
        for (String path : java.util.List.of("/admin/connection-profiles",
                "/admin/connection-profiles/doc-toolkit/versions",
                "/admin/connection-profiles/doc-toolkit/approve",
                "/admin/connection-profiles/doc-toolkit/disable",
                "/admin/connection-profiles/doc-toolkit/versions/1/grants",
                "/admin/connection-profiles/doc-toolkit/versions/1/grants/2/revoke",
                "/admin/environment-bindings", "/admin/environment-bindings/doc-toolkit/versions",
                "/admin/environment-bindings/doc-toolkit/approve", "/admin/environment-bindings/doc-toolkit/disable")) {
            var template = PlatformBuildRoutes.template("POST", path);
            assertThat(template).as(path).isNotNull();
            assertThat(PlatformBuildRoutes.auditedCapability("POST", template)).isEqualTo("auth.grant");
            assertThat(PlatformBuildRoutes.call(routes, "POST", template, subject).target()).isEqualTo("app");
            assertThat(PlatformBuildRoutes.template("PUT", path)).isNull();
        }
        assertThat(PlatformBuildRoutes.template("POST", "/admin/connection-profiles/doc-toolkit/rotate")).isNull();
        assertThat(PlatformBuildRoutes.template("POST", "/admin/connection-profiles/doc-toolkit/versions/0/grants")).isNull();
        assertThat(PlatformBuildRoutes.template("POST", "/v1/connection-profiles")).isNull();
    }

    private static void assertRoute(String method, String path, String template, String capability) {
        assertThat(PlatformBuildRoutes.template(method, path)).isEqualTo(template);
        assertThat(PlatformBuildRoutes.requiredCapability(method, template)).isEqualTo(capability);
        var call = PlatformBuildRoutes.call(new ServiceRoutePolicy(), method, template, new SubjectKey("a", "user"));
        assertThat(call.target()).isEqualTo("skill");
    }

    @Test
    void builtinDirectoryWritesAndApplicationOverrideUseTheirOwningServices() {
        assertRoute("GET", "/admin/builtin-skills", "/admin/builtin-skills", "auth.grant");
        assertRoute("PUT", "/admin/builtin-skills/pilot", "/admin/builtin-skills/pilot", "auth.grant");
        assertRoute("PUT", "/admin/builtin-skills/doc_docx_read", "/admin/builtin-skills/{skillCode}", "auth.grant");
        assertRoute("POST", "/admin/builtin-skills/doc_docx_read/emergency",
                "/admin/builtin-skills/{skillCode}/emergency", "auth.grant");
        assertThat(PlatformBuildRoutes.template("DELETE", "/admin/builtin-skills/pilot")).isNull();
        assertThat(PlatformBuildRoutes.template("GET", "/internal/skills/builtin")).isNull();
        var path = PlatformBuildRoutes.template("POST", "/admin/apps/pilot/draft/builtin-skill-refs");
        var call = PlatformBuildRoutes.call(new ServiceRoutePolicy(), "POST", path, new SubjectKey("test", "editor"));
        assertThat(call.target()).isEqualTo("app");
        assertThat(call.action()).isEqualTo("proxy.app.post.AppController.builtinSkillRefs");
        assertThat(PlatformBuildRoutes.template("GET", "/admin/apps/pilot/draft/builtin-skill-refs")).isNull();
    }

    @Test
    void capabilityPackageWritesRequireTheExistingGlobalBuildAuthority() {
        var routes = new ServiceRoutePolicy();
        for (var path : java.util.List.of("/admin/capability-packages/import",
                "/admin/capability-packages/13/bindings/resolve", "/admin/capability-packages/13/applications")) {
            var template = PlatformBuildRoutes.template("POST", path);
            var call = PlatformBuildRoutes.call(routes, "POST", template, new SubjectKey("tenant", "editor"));
            assertThat(PlatformBuildRoutes.auditedCapability("POST", template)).isEqualTo("agent.build");
            assertThat(call.target()).isEqualTo("app");
            assertThat(PlatformBuildRoutes.template("PUT", path)).isNull();
        }
        assertThat(PlatformBuildRoutes.template("POST", "/admin/capability-packages/0/bindings/resolve")).isNull();
        assertThat(PlatformBuildRoutes.template("GET", "/internal/capability-package-skills/draft/versions/1")).isNull();
    }

    @Test
    void capabilitySkillMetadataIsReservedForAuthorizedBindingAndAssembly() {
        var root = PlatformBuildRoutes.resource(new SubjectKey("tenant", "editor"));
        var resolve = "proxy.app.post.CapabilityPackageBindingController.resolve";
        assertThat(CapabilityPackageBindingCalls.acceptsParent("gateway", "app", resolve, root, "PORTAL")).isTrue();
        assertThat(CapabilityPackageBindingCalls.acceptsParent("gateway", "app", resolve, root, "INTEGRATION")).isFalse();
        assertThat(CapabilityPackageBindingCalls.acceptsParent("skill", "app", resolve, root, "PORTAL")).isFalse();
        assertThat(CapabilityPackageBindingCalls.acceptsParent("gateway", "app",
                "proxy.app.post.CapabilityPackageController.importPackage", root, "PORTAL")).isFalse();
        assertThat(CapabilityPackageBindingCalls.exactPath("/internal/capability-package-skills/safe/versions/2")).isTrue();
        assertThat(CapabilityPackageBindingCalls.exactPath("/internal/capability-package-skills/safe/versions/latest")).isFalse();
    }
}
