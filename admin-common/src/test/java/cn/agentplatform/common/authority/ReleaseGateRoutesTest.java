package cn.agentplatform.common.authority;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ReleaseGateRoutesTest {
    @Test
    void readsAndWritesHaveSeparateExactRoutes() {
        String state = "/admin/release-gate";
        String decisions = state + "/decisions";
        var subject = new SubjectKey("test", "operator");
        var routes = new ServiceRoutePolicy();
        assertThat(PlatformBuildRoutes.template("GET", state)).isEqualTo(state);
        assertThat(PlatformBuildRoutes.template("POST", state)).isNull();
        assertThat(PlatformBuildRoutes.template("GET", decisions)).isNull();
        assertThat(PlatformBuildRoutes.requiredCapability("POST", decisions)).isEqualTo("release.authorize");
        assertThat(PlatformBuildRoutes.call(routes, "GET", state, subject).target()).isEqualTo("app");
    }
}
