package cn.agentplatform.app.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class HostVersionReportsTest {
    @Test void normalServiceAndOtherApplicationDelegationsCannotAcknowledge() {
        var controller = new cn.agentplatform.app.api.HostVersionController(null, "dev-hmac");
        for (var jwt : java.util.List.of(
                org.springframework.security.oauth2.jwt.Jwt.withTokenValue("test").header("alg","HS256")
                        .claim("token_use","service").build(),
                org.springframework.security.oauth2.jwt.Jwt.withTokenValue("test").header("alg","HS256")
                        .claim("token_use","service").claim("host_report_app","other").claim("host_report_credential",1).build())) {
            assertThatThrownBy(() -> controller.acknowledge("app",Json.tree(java.util.Map.of()),jwt))
                    .isInstanceOf(PlatformException.class).hasMessageContaining("集成身份");
        }
    }
    @Test void rejectsUnregisteredSdkVersionsAndIdentityOrClockInPayload() {
        for (String input : new String[]{
            "{\"sdkVersion\":\"90.0.0\",\"appVersion\":1}",
            "{\"sdkVersion\":\"1.1.0\",\"appVersion\":1,\"environment\":\"test\"}",
            "{\"sdkVersion\":\"1.1.0\",\"appVersion\":1,\"reportedAt\":\"now\"}",
            "{\"sdkVersion\":\"1.1.0\",\"appVersion\":1,\"configReleaseId\":\"ref\"}",
            "{\"sdkVersion\":\"1.1.0\",\"appVersion\":\"1\"}"}) {
            assertThatThrownBy(() -> HostVersionReports.report(Json.read(input))).isInstanceOf(PlatformException.class);
        }
        assertThat(HostVersionReports.report(Json.read("{\"sdkVersion\":\"1.1.0\",\"appVersion\":2}")).appVersion()).isEqualTo(2);
    }
}
