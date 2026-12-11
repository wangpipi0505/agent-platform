package cn.agentplatform.app.api;

import cn.agentplatform.app.application.HostVersionReports;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.IntegrationRuntimeRoutes;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
public class HostVersionController {
    private final HostVersionReports reports;
    private final boolean iam;
    public HostVersionController(HostVersionReports reports, @Value("${agent.security.mode:dev-hmac}") String mode) {
        this.reports = reports;
        this.iam = "iam".equals(mode);
    }

    @PostMapping("/v1/apps/{code}/host-reports")
    public Object acknowledge(@PathVariable String code, @RequestBody JsonNode body, @AuthenticationPrincipal Jwt jwt) {
        long id;
        if (iam) {
            var scope = IntegrationRuntimeRoutes.currentHostReportScope(code);
            if (scope == null) throw denied();
            id = scope.credentialId();
        } else {
            if (jwt == null || !"service".equals(jwt.getClaimAsString("token_use"))
                    || !code.equals(jwt.getClaimAsString("host_report_app"))
                    || !(jwt.getClaim("host_report_credential") instanceof Number credential)) throw denied();
            id = credential.longValue();
        }
        reports.accept(Actor.current(), code, id, body);
        return ApiResponse.ok(true);
    }

    private static PlatformException denied() {
        return new PlatformException(403, "HOST_SCOPE_REQUIRED", "宿主回报需要已验证的集成身份");
    }
}
