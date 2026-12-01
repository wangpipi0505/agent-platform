package cn.agentplatform.app.api;

import cn.agentplatform.app.application.PlatformAccessService;
import cn.agentplatform.app.application.PlatformGrantService;
import cn.agentplatform.app.infra.PlatformUserDirectory;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import cn.agentplatform.common.authority.PortalTaskRoutes;
import cn.agentplatform.common.authority.PortalRuntimeRoutes;
import cn.agentplatform.common.PlatformException;
import org.springframework.web.bind.annotation.PostMapping;
import cn.agentplatform.common.authority.SubjectKey;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
public class PlatformAuthorizationController {
    private final PlatformAccessService access;
    private final PlatformGrantService grants;
    private final PlatformUserDirectory directory;

    public PlatformAuthorizationController(PlatformAccessService access, PlatformGrantService grants,
                                           PlatformUserDirectory directory) {
        this.access = access;
        this.grants = grants;
        this.directory = directory;
    }

    @GetMapping("/internal/platform-authorization/session")
    public Object session() {
        var identity = Actor.current();
        var subject = new SubjectKey(identity.tenantId(), identity.principalId());
        AuthorityContext.requireFor(identity, PlatformBuildRoutes.resource(subject));
        return ApiResponse.ok(access.session(identity));
    }

    public record BuildWrite(String method, String template) {}

    @PostMapping(PlatformBuildRoutes.BUILD_WRITE)
    public Object buildWrite(@RequestBody BuildWrite request) {
        var actor = Actor.current();
        var subject = new SubjectKey(actor.tenantId(), actor.principalId());
        AuthorityContext.requireFor(actor, PlatformBuildRoutes.writeResource(subject, request.method(), request.template()));
        access.requireBuildWrite(actor, request.method(), request.template());
        return ApiResponse.ok(Map.of("tenantId", actor.tenantId(), "principalId", actor.principalId(), "allowed", true));
    }

    public record ConsoleRead(String template, String appCode) {}

    @PostMapping(ConsoleReadRoutes.ACCESS)
    public Object consoleRead(@RequestBody ConsoleRead request) {
        var actor = Actor.current();
        var subject = new SubjectKey(actor.tenantId(), actor.principalId());
        var route = ConsoleReadRoutes.requireTemplate(request.template());
        AuthorityContext.requireFor(actor, ConsoleReadRoutes.accessResource(subject, route, request.appCode()));
        access.requireConsoleRead(actor, route, request.appCode());
        return ApiResponse.ok(Map.of("tenantId", actor.tenantId(), "principalId", actor.principalId(), "allowed", true));
    }

    @GetMapping(PortalRuntimeRoutes.ACCESS_PATH)
    public Object runtime() {
        var current = AuthorityContext.current();
        var actor = Actor.current();
        AuthorityContext.requireFor(actor, current.call().resource());
        return ApiResponse.ok(Map.of("tenantId", actor.tenantId(), "principalId", actor.principalId(),
                "roleScopes", access.runtime(actor)));
    }

    public record TaskScopeQuery(String appCode) {}

    @PostMapping("/internal/platform-authorization/owned-task")
    public Object ownedTask(@RequestBody TaskScopeQuery query) {
        var current = AuthorityContext.current();
        String code = query.appCode();
        if (code == null || !code.matches("[A-Za-z][A-Za-z0-9_-]{0,63}"))
            throw new PlatformException(400, "APP_CODE_INVALID", "无效的应用标识");
        String permission = PortalTaskRoutes.permission(current.call().resource());
        return ApiResponse.ok(access.requireOwnedTask(current.actor(), permission, code));
    }

    @GetMapping("/admin/platform-authorization/users")
    public Object users(@RequestParam String q) {
        var actor = Actor.current();
        access.require(actor, PlatformAccessService.GRANT, null);
        return ApiResponse.ok(directory.search(actor.tenantId(), q));
    }

    @GetMapping("/admin/platform-authorization/grants")
    public Object grants(@RequestParam String subject) {
        return ApiResponse.ok(grants.grants(Actor.current(), subject));
    }

    @PutMapping("/admin/platform-authorization/grants")
    public Object save(@RequestBody GrantChange change) {
        var actor = Actor.current();
        access.require(actor, PlatformAccessService.GRANT, null);
        directory.requireActive(actor.tenantId(), change.subject());
        grants.save(actor, change.subject(), change.role(), change.appScope(), change.expiresAt());
        return ApiResponse.ok(Map.of("saved", true));
    }

    @DeleteMapping("/admin/platform-authorization/grants")
    public Object revoke(@RequestBody GrantKey grant) {
        grants.revoke(Actor.current(), grant.subject(), grant.role());
        return ApiResponse.ok(Map.of("revoked", true));
    }

    @GetMapping("/admin/platform-authorization/audit")
    public Object audit(@RequestParam String subject) {
        return ApiResponse.ok(grants.audit(Actor.current(), subject));
    }

    @GetMapping("/admin/platform-authorization/configuration-audit")
    public Object configurationAudit() {
        return ApiResponse.ok(grants.configurationAudit(Actor.current()));
    }

    public record GrantChange(String subject, String role, List<String> appScope, Instant expiresAt) {}
    public record GrantKey(String subject, String role) {}
}
