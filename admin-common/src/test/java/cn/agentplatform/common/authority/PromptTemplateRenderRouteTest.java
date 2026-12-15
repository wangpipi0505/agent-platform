package cn.agentplatform.common.authority;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PromptTemplateRenderRouteTest {
    @Test
    void bindsOnlyTheExactPortalRenderMethodToThePortalBuildResource() {
        String path = "/admin/prompt-templates/approved-code-text/versions/1/render";
        String template = PlatformBuildRoutes.template("POST", path);
        var subject = new SubjectKey("tenant", "builder");
        var call = PlatformBuildRoutes.call(new ServiceRoutePolicy(), "POST", template, subject);

        assertThat(template).isEqualTo("/admin/prompt-templates/{code}/versions/{version}/render");
        assertThat(call.target()).isEqualTo("app");
        assertThat(call.action()).isEqualTo("proxy.app.post.AppController.templateRender");
        assertThat(call.resource()).isEqualTo(PlatformBuildRoutes.resource(subject));
        assertThat(PlatformBuildRoutes.template("GET", path)).isNull();
        assertThat(PlatformBuildRoutes.template("POST", path.replace("/1/", "/0/"))).isNull();
        assertThat(PlatformBuildRoutes.template("POST", path + "/extra")).isNull();
    }
}
