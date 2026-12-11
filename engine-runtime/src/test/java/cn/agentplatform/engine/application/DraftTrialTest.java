package cn.agentplatform.engine.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DraftTrialTest {
    final Actor editor = new Actor("demo", "catalog-editor", Set.of("EDITOR"), Map.of());
    final String sha = "a".repeat(64);
    ObjectNode snapshot() {
        var snapshot = Json.object().put("draftRev", 3).put("candidateSha256", sha);
        snapshot.set("config", Json.read("""
                {"tools":[{"code":"list","execution":{"readonly":true,"sideEffect":false}},
                {"code":"archive","execution":{"readonly":false,"sideEffect":true,"confirmRoles":["APPROVER"]}},
                {"code":"unknown","execution":{}},
                {"code":"unconfirmed","execution":{"readonly":false,"sideEffect":true}}]}
                """));
        return snapshot;
    }
    ObjectNode request(boolean writes) {
        var req = Json.object();
        req.putObject("draftTrial").put("draftRev",3).put("candidateSha256",sha)
            .put("tenantId","demo").put("principalId","catalog-editor").put("allowWrites",writes);
        return req;
    }
    @Test void oldAndCurrentClientsDefaultToProvenReadOnly() {
        for (var req : new ObjectNode[]{Json.object(), request(false)}) {
            var snapshot = snapshot();
            DraftTrial.freeze(snapshot, req, editor);
            assertEquals(1, snapshot.at("/config/tools").size());
            assertEquals("list", snapshot.at("/config/tools/0/code").asText());
            assertFalse(snapshot.at("/draftTrial/allowWrites").asBoolean());
        }
    }
    @Test void enabledWritesKeepTheRegisteredRealApprovalPolicy() {
        var snapshot = snapshot();
        DraftTrial.freeze(snapshot, request(true), editor);
        assertEquals(2, snapshot.at("/config/tools").size());
        assertEquals("APPROVER", snapshot.at("/config/tools/1/execution/confirmRoles/0").asText());
        assertEquals(editor.principalId(), snapshot.at("/draftTrial/principalId").asText());
    }
    @Test void staleRevisionOrDigestOrOtherIdentityCannotStart() {
        for (var field : new String[]{"draftRev","candidateSha256","tenantId","principalId","allowWrites","roles"}) {
            var req = request(false);
            ((ObjectNode)req.get("draftTrial")).put(field,"different");
            assertThrows(PlatformException.class, () -> DraftTrial.freeze(snapshot(),req,editor),field);
        }
    }
    @Test void fixedFlowWritesRequireOptInAndTheExactResolvedApprovalPolicy() {
        var snapshot = snapshot();
        snapshot.set("definition",Json.read("""
                {"nodes":[{"type":"SKILL","skillRef":{"code":"archive","execution":{
                  "readonly":false,"sideEffect":true,"confirmRoles":["APPROVER"]}}}]}
                """));
        assertThrows(PlatformException.class,() -> DraftTrial.freeze(snapshot,request(false),editor));
        assertDoesNotThrow(() -> DraftTrial.freeze(snapshot,request(true),editor));
        ((ObjectNode)snapshot.at("/definition/nodes/0/skillRef/execution")).remove("confirmRoles");
        assertThrows(PlatformException.class,() -> DraftTrial.freeze(snapshot,request(true),editor));
    }
}
