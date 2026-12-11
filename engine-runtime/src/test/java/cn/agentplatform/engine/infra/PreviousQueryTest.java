package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Json;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PreviousQueryTest {
    static final String ASK = "请只复述刚才的场景总数，并写明来源。";
    static final String AT = "2026-12-11T02:03:04Z";
    @Test void receiptsRequireExplicitBooleanFromTheAuthoritativeCallback() {
        assertNull(ToolCalls.callbackMock(Json.read("{}")));
        assertNull(ToolCalls.callbackMock(Json.read("{\"isMock\":\"false\"}")));
        assertFalse(ToolCalls.callbackMock(Json.read("{\"isMock\":false}")));
        assertTrue(ToolCalls.callbackMock(Json.read("{\"isMock\":false,\"result\":{\"isMock\":true}}")));
    }
    @Test void exclusiveRestatementOnly() {
        assertTrue(PreviousQuery.restatement(ASK));
        assertTrue(PreviousQuery.restatement("请复述刚才的待确认事项总数和来源，不要重新查询。"));
        assertTrue(PreviousQuery.restatement("请复述刚才的待审批总数，并注明来源；无需重新查询。"));
        assertTrue(PreviousQuery.restatement("请复述刚才的待审批总数，并注明来源;无需重新查询。"));
        assertFalse(PreviousQuery.restatement("请复述刚才的待审批总数，并注明来源；无需重新查询；再批准第一项。"));
        for (String text : List.of("不要复述上次结果，请刷新","请复述上轮并重新核实最新数量",
                "请复述上一轮，然后删除申请","如果上一次失败则复述","上次场景和这次权限的来源是什么",
                "请复述上轮审批状态，再按上轮结果处理","复述与上次无关的材料","restate the previous result and refresh"))
            assertFalse(PreviousQuery.restatement(text),text);
    }
    @Test void protectedRestatementRequiresImmediateFrozenProof() {
        var input = Json.tree(Map.of("message",ASK));
        var turn = Map.of("turnNo",2,"sessionId","s_"+"a".repeat(32));
        var evidence = Map.of("turnNo",1,"serverReadQueryAt",AT,"runId","r_"+"b".repeat(32),
                "inputScopeSha256","c".repeat(64),"outputScopeSha256","d".repeat(64),"user","query","assistant","1");
        var snapshot = Map.of("chatSession",turn,"portalHistory",Map.of("priorTurns",List.of(evidence)));
        assertEquals(AT,PreviousQuery.fromAuthorizedHistory(Json.tree(snapshot),input));
        assertNull(PreviousQuery.fromAuthorizedHistory(Json.tree(Map.of("chatSession",Map.of("turnNo",3),
                "portalHistory",Map.of("priorTurns",List.of(evidence)))),input));
        assertNull(PreviousQuery.fromAuthorizedHistory(Json.tree(Map.of("chatSession",turn,"portalHistory",
                Map.of("priorTurns",List.of(Map.of("assistant",AT,"turnNo",1))))),input));
        assertNull(PreviousQuery.fromAuthorizedHistory(Json.tree(snapshot),Json.tree(Map.of("message","不要复述，请刷新"))));
    }
    @Test void modelOutputAndArbitraryEventsCannotSupplyAQueryReceipt() {
        assertNull(PreviousQuery.terminalReceipt(Json.tree(Map.of("type","MODEL_COMPLETED","payload",Map.of("serverReadQueryAt",AT))),11));
        var event = Map.of("type","RUN_FINISHED","run_id",11,"payload",Map.of("status","SUCCEEDED","serverReadQueryAt",AT));
        assertEquals(AT,PreviousQuery.terminalReceipt(Json.tree(event),11));
        assertNull(PreviousQuery.terminalReceipt(Json.tree(event),12));
    }
}
