package cn.agentplatform.engine.infra;
import cn.agentplatform.common.Json;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FixedAccountCountsTest {
    @Test void aCompoundAnswerKeepsOtherFactsAndGuidanceWithoutRepeatingPersonalCounts() {
        String verified="接入账号可见的待办合计 0 项。";
        String mixed="你的待办有 0 项。场景清单有 12 个。\n打开确认中心，选择高危确认。";
        String clean=FixedAccountCounts.present(mixed,verified,"先查待办，再说明操作指南",false);
        assertTrue(clean.contains(verified));
        assertFalse(clean.contains("你的待办"));
        assertTrue(clean.contains("场景清单有 12 个。"));
        assertTrue(clean.contains("打开确认中心，选择高危确认。"));
        assertEquals(clean,FixedAccountCounts.present(mixed,verified,"查询",true));
        assertEquals(verified,FixedAccountCounts.present(mixed,verified,"查询待办",false));
    }

    @Test void validatedStructuredAnswersKeepOtherValuesAndRejectAPersonalAttribution() {
        assertFalse(FixedAccountCounts.claimsPersonalQuantity(Json.read("{\"source\":\"接入账号\",\"total\":0,\"other\":{\"sceneCount\":12}}")));
        assertTrue(FixedAccountCounts.claimsPersonalQuantity(Json.read("{\"response\":[\"你的待办有0项。\"]}")));
        assertTrue(FixedAccountCounts.claimsPersonalQuantity(Json.read("{\"myPendingTotal\":0}")));
        var instructions=FixedAccountCounts.present("1. 打开确认中心。场景有12个，当前没有待你确认的事项。","接入账号 0 项。","查询待办，并说明步骤",false);
        assertTrue(instructions.contains("1. 打开确认中心。"));
        assertTrue(instructions.contains("场景有12个"));
        assertFalse(instructions.contains("待你确认"));
    }

    @Test void aFixedCredentialProducesAccountScopedTotalsOnly() {
        var tool=Json.read("""
          {"code":"ap-get-confirmation-counts","execution":{"readonly":true,"sideEffect":false},
           "contract":{"endpoint":"http://127.0.0.1:18080/admin/confirmation-center/counts","httpMethod":"GET","authScheme":"BEARER","authRef":"vault:fixture"}}
          """);
        var facts=Json.read("{\"code\":\"OK\",\"data\":{\"publishReview\":0,\"highRisk\":1,\"planConfirmation\":0,\"draftMemory\":0,\"total\":1}}");
        assertTrue(FixedAccountCounts.declared(tool));
        var text=FixedAccountCounts.text(facts,false);
        assertTrue(text.contains("接入账号"));
        assertTrue(text.contains("合计 1 项"));
        assertFalse(text.contains("你的"));
        ((com.fasterxml.jackson.databind.node.ObjectNode)facts.path("data")).put("total",0);
        assertFalse(FixedAccountCounts.text(facts,false).contains("合计"));
        ((com.fasterxml.jackson.databind.node.ObjectNode)tool.path("contract")).remove("authRef");
        assertFalse(FixedAccountCounts.declared(tool));
    }
}
