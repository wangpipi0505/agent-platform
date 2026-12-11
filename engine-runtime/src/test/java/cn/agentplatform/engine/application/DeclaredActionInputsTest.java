package cn.agentplatform.engine.application;
import cn.agentplatform.common.Json;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
class DeclaredActionInputsTest {
 private final com.fasterxml.jackson.databind.JsonNode tool=Json.read("{\"execution\":{\"approval\":{\"businessIntentInput\":\"requestRef\"}},\"contract\":{\"inputSchema\":{\"properties\":{\"requestRef\":{\"type\":\"string\"}}}}}");
 @Test void bindsOnlyTheDeclaredKeyAndPreservesBusinessParameters(){
 var arguments=Json.read("{\"requestRef\":\"model prose\",\"approvalId\":133,\"body\":{\"reason\":\"合成测试\"}}");
 var actual=DeclaredActionInputs.bind(tool,Json.read("{\"requestRef\":\"demo-133\"}"),arguments);
 assertThat(actual.path("requestRef").asText()).isEqualTo("demo-133");
 assertThat(actual.path("body")).isEqualTo(arguments.path("body"));assertThat(actual.path("approvalId")).isEqualTo(arguments.path("approvalId"));
 assertThat(arguments.path("requestRef").asText()).isEqualTo("model prose");
 }
 @Test void neverGuessesAnArbitraryBusinessFieldOrInventsAnIntent(){
 var args=Json.read("{\"requestRef\":\"business-order\"}");
 assertThat(DeclaredActionInputs.bind(Json.read("{}"),Json.read("{\"requestRef\":\"other\"}"),args)).isEqualTo(args);
 assertThat(DeclaredActionInputs.bind(tool,Json.read("{}"),args)).isEqualTo(args);
 } 
}
