package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import cn.agentplatform.common.authority.SubjectKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Applies the tenant-wide platform build grant to the direct EX-10 management endpoints. */
@Component
final class CapabilityPackageAccess {
    private final PlatformAccessService platform;
    private final boolean iam;

    CapabilityPackageAccess(PlatformAccessService platform, @Value("${agent.security.mode:dev-hmac}") String mode) {
        this.platform = platform;
        iam = "iam".equals(mode);
    }

    static Actor editor(CapabilityPackageAccess access, String template, String action) {
        var actor = Actor.current();
        if (access == null || !access.iam) {
            actor.requireRole("EDITOR");
            return actor;
        }
        var expected = PlatformBuildRoutes.resource(new SubjectKey(actor.tenantId(), actor.principalId()));
        var grant = AuthorityContext.requireFor(actor, expected);
        if (!"gateway".equals(grant.caller()) || !"app".equals(grant.call().target())
                || !action.equals(grant.call().action()) || !"PORTAL".equals(grant.operation().originKind())) {
            throw new PlatformException(403, "AUTHORITY_RESOURCE_MISMATCH", "能力包操作缺少当前门户构建授权");
        }
        access.platform.requireBuildWrite(actor, "POST", template);
        return actor;
    }
}
