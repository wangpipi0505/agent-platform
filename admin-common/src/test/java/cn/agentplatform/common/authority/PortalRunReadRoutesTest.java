package cn.agentplatform.common.authority;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PortalRunReadRoutesTest {
    private static final String RUN = "r_" + "1234".repeat(8);
    private static final String BASE = "/v1/runs/" + RUN;

    @Test
    void delegatesOnlyThreeReadRoutesAndBindsBothRunAndApplication() {
        var routes = new ServiceRoutePolicy();
        for (var suffix : new String[]{"", "/events", "/semantic-results"}) {
            String path = BASE + suffix;
            assertThat(PortalRuntimeRoutes.matches("GET", path)).isTrue();
            assertThat(PortalRuntimeRoutes.matches("POST", path)).isFalse();
            var one = PortalRuntimeRoutes.call(routes, "GET", path, new String[]{"alpha"});
            var other = PortalRuntimeRoutes.call(routes, "GET", path, new String[]{"beta"});
            assertThat(one.target()).isEqualTo("engine");
            assertThat(one.resource()).isNotEqualTo(other.resource());
            assertThatThrownBy(() -> PortalRuntimeRoutes.call(routes, "GET", path, null))
                    .isInstanceOf(cn.agentplatform.common.PlatformException.class);
            assertThatThrownBy(() -> PortalRuntimeRoutes.call(routes, "GET", path, new String[]{"alpha", "beta"}))
                    .isInstanceOf(cn.agentplatform.common.PlatformException.class);
        }
        assertThat(PortalRuntimeRoutes.matches("GET", BASE + "/approvals")).isFalse();
        assertThat(PortalRuntimeRoutes.matches("GET", "/admin/runs/" + RUN)).isFalse();
    }
}
