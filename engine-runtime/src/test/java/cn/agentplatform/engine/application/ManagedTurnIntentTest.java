package cn.agentplatform.engine.application;
import cn.agentplatform.common.Json;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
class ManagedTurnIntentTest {
 private final String tool="{\"execution\":{\"sideEffect\":true,\"approval\":{\"mode\":\"SINGLE_STEP\",\"businessIntentInput\":\"ref\"}},\"contract\":{\"inputSchema\":{\"properties\":{\"ref\":{\"type\":\"string\"}},\"required\":[\"record\"]}}}";
 private final String snapshot="{\"config\":{\"inputs\":[{\"name\":\"ref\",\"type\":\"STRING\",\"required\":false}],\"tools\":["+tool+"]}}";
 private final String body="{\"requestId\":\"msg-1\",\"assistantIntentMode\":\"per-operation\",\"inputs\":{\"message\":\"演示申请\"}}";
 private String value(String snap,String req,String principal){return ManagedTurnIntent.freeze(Json.read(snap),Json.read(req),"app","session","tenant",principal).at("/inputs/ref").asText("");}
 @Test void stableForTheSameAdmittedTurnAndDifferentForOtherPrincipalsOrRequests(){
 var a=value(snapshot,body,"p1");assertThat(a).matches("aiop_[a-f0-9]{48}");assertThat(value(snapshot,body,"p1")).isEqualTo(a);
 assertThat(value(snapshot,body,"p2")).isNotEqualTo(a);assertThat(value(snapshot,body.replace("msg-1","msg-2"),"p1")).isNotEqualTo(a);
 }
 @Test void neverFillsManualRequiredUndeclaredOrExternallyAssignedBusinessNumbers(){
 assertThat(value(snapshot,body.replace("per-operation","manual"),"p")).isEmpty();
 assertThat(value(snapshot.replace("\"required\":false","\"required\":true"),body,"p")).isEmpty();
 assertThat(value(snapshot.replace("[\"record\"]","[\"record\",\"ref\"]"),body,"p")).isEmpty();
 assertThat(value(snapshot.replace("businessIntentInput","otherInput"),body,"p")).isEmpty();
 assertThat(value(snapshot,body.replace("\"message\":","\"ref\":\"business-17\",\"message\":"),"p")).isEqualTo("business-17");
 }
}
