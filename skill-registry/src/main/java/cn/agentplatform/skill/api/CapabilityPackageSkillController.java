package cn.agentplatform.skill.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.CapabilityPackageBindingCalls;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.skill.application.SkillCatalog;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Internal read reserved for an authorized EX-10 binding or application assembly. */
@RestController
public final class CapabilityPackageSkillController {
    private final SkillCatalog skills;

    public CapabilityPackageSkillController(SkillCatalog skills) {
        this.skills = skills;
    }

    @GetMapping("/internal/capability-package-skills/{code}/versions/{version}")
    public Object registeredVersion(@PathVariable String code, @PathVariable int version) {
        var actor = Actor.current();
        var root = PlatformBuildRoutes.resource(new SubjectKey(actor.tenantId(), actor.principalId()));
        var verified = AuthorityContext.requireFor(actor, root);
        if (!"app".equals(verified.caller()) || !"PORTAL".equals(verified.operation().originKind())
                || !"skill".equals(verified.call().target())
                || !CapabilityPackageBindingCalls.SKILL_ACTION.equals(verified.call().action())
                || !CapabilityPackageBindingCalls.exactPath("/internal/capability-package-skills/" + code + "/versions/" + version)) {
            throw new PlatformException(403, "AUTHORITY_RESOURCE_MISMATCH", "能力包技能读取的授权范围不符");
        }
        return ApiResponse.ok(skills.registeredVersion(code, version));
    }
}
