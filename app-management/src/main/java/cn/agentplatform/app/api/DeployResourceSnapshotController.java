package cn.agentplatform.app.api;

import cn.agentplatform.app.application.DeployResourceSnapshots;
import cn.agentplatform.app.application.PlatformAccessService;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.AuthorityProperties;
import cn.agentplatform.common.authority.DeployResourceRoutes;
import cn.agentplatform.common.authority.IntegrationTaskRoutes;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;

@RestController
public class DeployResourceSnapshotController {
    private final DeployResourceSnapshots snapshots;
    private final PlatformAccessService access;
    private final AuthorityProperties authority;

    public DeployResourceSnapshotController(DeployResourceSnapshots snapshots,
            PlatformAccessService access, AuthorityProperties authority) {
        this.snapshots = snapshots;
        this.access = access;
        this.authority = authority;
    }

    @GetMapping("/internal/apps/{code}/deploy-resource-snapshot")
    public Object snapshot(@PathVariable String code,
            @RequestParam(required = false) String configReleaseId,
            @RequestParam(required = false) String releaseDigest,
            @RequestParam(required = false) String environment,
            @RequestParam(defaultValue = "false") boolean admission) {
        var actor = Actor.current();
        if (Set.of("dev-hmac", "test").contains(authority.mode()))
            return ApiResponse.ok(snapshots.load(actor, code, configReleaseId, releaseDigest, environment, admission));
        var current = DeployResourceRoutes.requireReceiver("app", DeployResourceRoutes.SNAPSHOT, code);
        var root = current.call().resource();
        var retained = AuthorityContext.requireInitialFor(actor, root);
        boolean diagnostic = DeployResourceRoutes.diagnostic(root, code);
        if ("PORTAL".equals(current.operation().originKind())) {
            access.require(actor, PlatformAccessService.VIEW, code);
            if (diagnostic && access.runtime(actor).entrySet().stream().noneMatch(entry ->
                    Set.of("ADMIN", "BUILDER", "OPERATOR").contains(entry.getKey()) && entry.getValue().allows(code)))
                throw new PlatformException(403, "RESOURCE_MANIFEST_FORBIDDEN", "当前工作区角色无权读取资源清单");
        }
        var snapshot = snapshots.load(actor, code, configReleaseId, releaseDigest, environment, !diagnostic);
        var version = Json.tree(snapshot);
        if (IntegrationTaskRoutes.versionRoot(root) && !DeployResourceRoutes.applicationVersion(root, code,
                version.path("appVersion").asInt(), version.path("candidateSha256").asText()))
            throw new PlatformException(409, "RELEASE_DIGEST_MISMATCH", "配置发布与授权候选不匹配");
        AuthorityContext.requireBound(retained);
        return ApiResponse.ok(snapshot);
    }
}
