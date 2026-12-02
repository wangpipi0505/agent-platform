package cn.agentplatform.model.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.model.application.PromptDraftGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PromptDraftController {
    private final PromptDraftGenerator generator;
    private final String securityMode;
    private final ServiceRoutePolicy routes = new ServiceRoutePolicy();

    public PromptDraftController(PromptDraftGenerator generator, @Value("${agent.security.mode:}") String securityMode) {
        this.generator = generator;
        this.securityMode = securityMode;
    }

    @PostMapping("/admin/prompt-template-drafts/generate")
    public ApiResponse<PromptDraftGenerator.Draft> generate(@RequestBody JsonNode body) {
        Actor actor = Actor.current();
        if ("iam".equals(securityMode)) {
            var current = AuthorityContext.current();
            var subject = new SubjectKey(actor.tenantId(), actor.principalId());
            var call = PlatformBuildRoutes.call(routes, "POST", PlatformBuildRoutes.PROMPT_DRAFT_GENERATE, subject);
            if (!"gateway".equals(current.caller()) || !"PORTAL".equals(current.operation().originKind())
                    || !call.equals(current.call())) {
                throw new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许生成模板初稿");
            }
        } else {
            actor.requireRole("EDITOR");
        }
        if (!body.isObject() || body.size() != 2 || !body.path("description").isTextual()
                || !body.path("dataClassification").isTextual()) {
            throw new PlatformException(400, "PROMPT_DRAFT_INVALID", "请输入软件或业务说明并确认数据分类");
        }
        return ApiResponse.ok(generator.generate(
                body.path("description").textValue(), body.path("dataClassification").textValue(), actor));
    }
}
