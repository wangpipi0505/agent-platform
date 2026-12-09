package cn.agentplatform.engine.domain;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DraftDebugFlowTest {
    @Test
    void allowsTheOwnedDagWithFrozenBreakpoints() {
        var snapshot = Json.read("""
                {"type":"FLOW","config":{},"definition":{"nodes":[{"id":"start","type":"START"},
                {"id":"end","type":"END"}],"edges":[{"from":"start","to":"end"}]},
                "debugControls":{"breakpoints":["end"],"mocks":[]}}
                """);
        GraphRules.requireDraftDebugFlow(snapshot);
        assertThatThrownBy(() -> GraphRules.requirePublishedFlow(snapshot)).isInstanceOf(PlatformException.class);
    }

    @Test
    void rejectsUnimplementedNodeAuthorityAndMocksBeforeDispatch() {
        var snapshot = Json.read("""
                {"type":"FLOW","definition":{"nodes":[{"id":"model","type":"LLM"}]},
                "debugControls":{"breakpoints":[],"mocks":[]}}
                """);
        assertThatThrownBy(() -> GraphRules.requireDraftDebugFlow(snapshot))
                .isInstanceOfSatisfying(PlatformException.class,
                        error -> assertThat(error.code()).isEqualTo("DRAFT_DEBUG_NODE_UNSUPPORTED"));
        var mocks = Json.read("""
                {"type":"FLOW","definition":{"nodes":[{"id":"start","type":"START"}]},
                "debugControls":{"breakpoints":[],"mocks":[{"skillCode":"read-service","mode":"FIXED"}]}}
                """);
        assertThatThrownBy(() -> GraphRules.requireDraftDebugFlow(mocks))
                .isInstanceOfSatisfying(PlatformException.class,
                        error -> assertThat(error.code()).isEqualTo("DRAFT_DEBUG_MOCK_UNSUPPORTED"));
    }
}
