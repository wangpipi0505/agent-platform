package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.engine.harness.context.CompactionStore;
import cn.agentplatform.engine.harness.session.SessionEvents;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompactionErrorEvidenceTest extends CompactionStoreTest {
    @Test
    void incompletePairAndFailedWindowProduceDistinctErrors() {
        String sid = pairedSession(3);
        sessions.append(sid, null, SessionEvents.TOOL_CALL,
                Json.tree(Map.of("callId", "open", "name", "public-check", "args", Map.of())), null);
        var range = new CompactionStore.ShadowRange(1, sessions.watermark(sid), List.of());
        var broken = assertThrows(PlatformException.class,
                () -> compaction.compact(sid, 1, "摘要", range, 512, "fixture-model"));
        assertEquals("COMPACTION_PAIRING_BROKEN", broken.code());
        assertEquals(409, broken.status());
        var failed = assertThrows(PlatformException.class, () -> compaction.switchWindowCheck(
                sid, 1, 999999, 60000, r -> { throw new IllegalStateException("fixture failure"); }, range));
        assertEquals("MODEL_SWITCH_COMPACTION_FAILED", failed.code());
        System.out.printf("COMPACTION_EVIDENCE pairing=%s http=%s window=%s http=%s%n",
                broken.code(), broken.status(), failed.code(), failed.status());
    }
}
