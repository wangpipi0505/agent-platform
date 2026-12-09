package cn.agentplatform.model.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityProperties;
import cn.agentplatform.common.authority.DeployResourceRoutes;
import cn.agentplatform.model.application.ModelCalls;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Map;

@RestController
public class DeployModelResourceController {
    private final ModelCalls calls;
    private final AuthorityProperties authority;

    public DeployModelResourceController(ModelCalls calls, AuthorityProperties authority) {
        this.calls = calls;
        this.authority = authority;
    }

    @PostMapping("/internal/deploy/resources/check")
    public Object check(@RequestBody JsonNode request) {
        var actor = Actor.current();
        String appCode = request.path("appCode").asText();
        if ("iam".equals(authority.mode()))
            DeployResourceRoutes.requireReceiver("model", DeployResourceRoutes.MODEL, appCode);
        DeployResourceRoutes.requireEnvironment(actor, request.path("environment").textValue());
        var resources = request.path("resources");
        if (!resources.isArray() || resources.size() > 32)
            throw new PlatformException(400, "INVALID_INPUT", "无效模型资源清单");
        var checks = new ArrayList<Map<String, String>>();
        for (var resource : resources) {
            String ref = resource.path("ref").asText();
            if (!"MODEL".equals(resource.path("kind").asText()) || ref.isBlank() || ref.length() > 200)
                throw new PlatformException(400, "INVALID_INPUT", "无效模型资源引用");
            String reason = "MODEL_READY";
            String status = "OK";
            try {
                calls.checkDeployModel(resource.path("binding"), appCode, actor);
            } catch (PlatformException failure) {
                reason = failure.code();
                status = switch (failure.status()) {
                    case 404 -> "MISSING";
                    case 409 -> "DISABLED";
                    case 401, 403, 429 -> "NO_AUTH";
                    default -> "CONNECTION_FAILED";
                };
            } catch (RuntimeException failure) {
                status = "CONNECTION_FAILED";
                reason = "MODEL_ENDPOINT_UNAVAILABLE";
            }
            checks.add(Map.of("kind", "MODEL", "ref", ref, "status", status,
                    "stage", "ADMISSION", "reasonCode", reason));
        }
        return ApiResponse.ok(Map.of("resources", checks));
    }
}
