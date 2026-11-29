package cn.agentplatform.engine.application;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TaskStepStaleEvidenceTest extends TaskDispatchTest {
    @Test
    void aCancelledStepRejectsItsPendingCompletionAndRecordsTheReason() {
        long task = agentTask("h26-r53-cancelled-step");
        seedStep(task, "entry", "READY");
        dispatcher.dispatch(task, "entry", null);
        var lease = dispatcher.claim(task, "entry", "h26-evidence", 60);
        int generation = ((Number) lease.get("generation")).intValue();
        assertEquals(1, db.update("update engine.task_step set state='CANCELLED',state_version=state_version+1 where task_id=? and step_id='entry' and state='RUNNING'", task));
        var rejected = assertThrows(PlatformException.class, () -> dispatcher.complete(task, "entry", "h26-evidence", generation, Digest.sha256("public result")));
        assertEquals(409, rejected.status());
        assertEquals("TASK_STEP_STALE", rejected.code());
        var state = db.queryForMap("select state,result_digest from engine.task_step where task_id=? and step_id='entry'", task);
        assertEquals("CANCELLED", state.get("state"));
        assertNull(state.get("result_digest"));
        var audit = db.queryForList("select type,payload::text as payload from engine.task_event where task_id=? and type='RECONCILIATION_REQUIRED'", task);
        assertEquals(1, audit.size());
        System.out.printf("STEP_STALE_EVIDENCE code=%s http=%s state=%s audit=%s count=%s%n", rejected.code(), rejected.status(), state.get("state"), audit.getFirst().get("type"), audit.size());
    }
}
