package cn.agentplatform.engine.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.engine.infra.RuntimeClients;
import cn.agentplatform.engine.infra.TraceStore;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionOnlineVersionTest {
    @Test void returnsOnlyTheAuthorizedCurrentPointerAndRechecksTheApplicationGuard() {
        var clients = mock(RuntimeClients.class);
        var sessions = new ChatSessions(mock(TraceStore.class), clients, null);
        var actor = new Actor("tenant","user",Set.of("USER"),Map.of());
        when(clients.publishedForRuntime("assistant",actor)).thenReturn(Json.read("""
            {"type":"CHAT","versionNo":3,"config":{"guard":{"roles":["USER"]}},"definition":{"private":"hidden"}}
            """),Json.read("""
            {"type":"CHAT","versionNo":4,"config":{"guard":{"roles":["EDITOR"]}}}
            """));
        assertThat(sessions.onlineVersion("assistant",actor)).isEqualTo(Map.of("appCode","assistant","versionNo",3));
        assertThatThrownBy(()->sessions.onlineVersion("assistant",actor)).isInstanceOf(PlatformException.class);
    }
}
