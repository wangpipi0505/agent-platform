package cn.agentplatform.common.authority;

import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PortalDocumentWriteRoutesTest {
    @Test
    void aDecisionTicketCannotBeReusedForAnotherWorkspaceRunOrNode() {
        var routes = new ServiceRoutePolicy();
        var run = "r_" + "a".repeat(32);
        var path = PortalRuntimeRoutes.DOCUMENT_APPROVALS + "/" + run + "/4";
        var call = PortalRuntimeRoutes.call(routes, "POST", path, new String[]{"one"});
        assertThat(call.resource()).isEqualTo(PortalRuntimeRoutes.documentWriteDecisionResource("one", run, 4));
        assertThat(call.resource()).isNotEqualTo(PortalRuntimeRoutes.documentWriteDecisionResource("one", run, 5));
        assertThat(call.resource()).isNotEqualTo(PortalRuntimeRoutes.documentWriteDecisionResource("one", "r_" + "b".repeat(32), 4));
        assertThat(call.resource()).isNotEqualTo(PortalRuntimeRoutes.documentWriteDecisionResource("two", run, 4));
        assertThat(call.resource()).isNotEqualTo(PortalRuntimeRoutes.documentWriteListResource("one"));
        assertThatThrownBy(() -> PortalRuntimeRoutes.call(routes, "POST", path, new String[]{"one", "two"}))
                .isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> PortalRuntimeRoutes.call(routes, "GET", PortalRuntimeRoutes.DOCUMENT_APPROVALS))
                .isInstanceOf(PlatformException.class);
        assertThat(PortalRuntimeRoutes.matches("GET", path)).isFalse();
        assertThat(PortalRuntimeRoutes.matches("POST", path + "/extra")).isFalse();
    }
}
