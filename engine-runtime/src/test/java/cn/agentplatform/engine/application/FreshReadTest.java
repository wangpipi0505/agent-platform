package cn.agentplatform.engine.application;
import cn.agentplatform.common.Json;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
class FreshReadTest {
 @Test void freshAndHistoricalQuestionsRemainDistinct(){
  assertThat(FreshRead.requested("重新查询当前演示库场景总数")).isTrue();
  assertThat(FreshRead.requested("现在有几条待审批单？")).isTrue();
  assertThat(FreshRead.requested("把刚才的数字写成一句话，不要重新查询。")).isFalse();
  assertThat(FreshRead.requested("现在批准这条申请")).isFalse();
  assertThat(FreshRead.requested("现在几点了？")).isFalse();
 }
 @Test void onlyDeclaredNonMutatingToolsQualify(){
  assertThat(FreshRead.readOnly(Json.read("{\"execution\":{\"readonly\":true,\"sideEffect\":false}}"))).isTrue();
  assertThat(FreshRead.readOnly(Json.read("{\"execution\":{\"readonly\":true,\"sideEffect\":true}}"))).isFalse();
 }
}
