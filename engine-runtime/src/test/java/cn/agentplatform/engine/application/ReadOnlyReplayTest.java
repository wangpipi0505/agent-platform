package cn.agentplatform.engine.application;

import cn.agentplatform.common.Json;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReadOnlyReplayTest {
    @Test void onlyExactReadContractCanBeOfferedOrDispatched() {
        var config=Json.read("""
                {"tools":[{"code":"lookup","skillVersionId":12,"contractDigest":"abc","execution":{"readonly":true,"sideEffect":false}},
                {"code":"act","skillVersionId":13,"contractDigest":"def","execution":{"readonly":false,"sideEffect":true}},
                {"code":"lookup","skillVersionId":14,"contractDigest":"abc","execution":{"readonly":true,"sideEffect":false}}]}
                """);
        var source=Json.read("{\"code\":\"lookup\",\"skillVersionId\":12,\"contractDigest\":\"abc\"}");
        assertEquals(1,FreshRead.restrictReplay(config,source).size());
        assertEquals(3,config.path("tools").size());
        assertTrue(FreshRead.restrictReplay(config,Json.read("{\"code\":\"act\",\"skillVersionId\":13,\"contractDigest\":\"def\"}")).isEmpty());
        assertTrue(FreshRead.restrictReplay(config,Json.read("{\"code\":\"lookup\",\"skillVersionId\":12,\"contractDigest\":\"stale\"}")).isEmpty());
    }
}
