package cn.agentplatform.skill.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.skill.application.PluginDiscoveryExecutor;
import cn.agentplatform.skill.application.PluginGovernance;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 插件治理基础 API（接口稿 §5.6；主方案 §6.2）。ADMIN 面：来源登记/列表、发现触发（202 QUEUED）
 * 与结果查询、版本启停（disable 带 reason）与授权/撤权。GUIDE 双轨走既有 /admin/skills 链路，
 * 不在本控制器。
 *
 * <p>R-6 接线：发现触发改走 {@link PluginDiscoveryExecutor#trigger(long)}——受理复用
 * {@link PluginGovernance#triggerDiscovery(long)}（ADMIN 校验、停用来源 409、批次号单调均不变），
 * 受理后派发实例内工作线程异步执行；遗弃行由执行器 {@code @Scheduled} pulse 兜底接管。
 * HTTP 契约不变：202 承载 {discoveryId,status:'QUEUED',batchNo}。
 */
@RestController
public class PluginGovernanceController {
    private final PluginGovernance governance;
    private final PluginDiscoveryExecutor discoveryExecutor;

    public PluginGovernanceController(PluginGovernance governance, PluginDiscoveryExecutor discoveryExecutor) {
        this.governance = governance;
        this.discoveryExecutor = discoveryExecutor;
    }

    @PostMapping("/admin/plugin-sources")
    public Object create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(governance.withReceipt("SOURCE_CREATE", "sources", body, () -> governance.createSource(body)));
    }

    @GetMapping("/admin/plugin-sources")
    public Object sources() {
        return ApiResponse.ok(governance.listSources());
    }

    /** 发现受理（异步）：202 承载 {discoveryId,status:'QUEUED'}，受理即派发执行器异步执行。 */
    @PostMapping("/admin/plugin-sources/{id}/discover")
    public ResponseEntity<Object> discover(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ResponseEntity.accepted().body(ApiResponse.ok(discoveryExecutor.trigger(id, body)));
    }

    @PostMapping("/admin/plugin-sources/{id}/enable")
    public Object enableSource(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(governance.withReceipt("SOURCE_ENABLE", Long.toString(id), body, () -> governance.enableSource(id)));
    }

    @PostMapping("/admin/plugin-sources/{id}/disable")
    public Object disableSource(@PathVariable long id, @RequestBody Map<String, Object> body) {
        if (!(body.get("reason") instanceof String reason) || reason.isBlank() || reason.length() > 512)
            throw new PlatformException(400, "INVALID_PLUGIN_REQUEST", "来源停用须提供原因");
        return ApiResponse.ok(governance.withReceipt("SOURCE_DISABLE", Long.toString(id), body, () -> governance.disableSource(id)));
    }

    @GetMapping("/admin/plugin-sources/{id}/discoveries/{discoveryId}")
    public Object discovery(@PathVariable long id, @PathVariable String discoveryId) {
        return ApiResponse.ok(governance.discovery(id, discoveryId));
    }

    @GetMapping("/admin/plugins")
    public Object plugins(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long source,
            @RequestParam(required = false) String appCode,
            HttpServletRequest request) {
        requireScopedRead(request);
        return ApiResponse.ok(governance.listPlugins(status, source, appCode));
    }

    @PostMapping("/admin/plugins/{versionId}/enable")
    public Object enable(@PathVariable long versionId, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(governance.enableConfirmedVersion(versionId, body));
    }

    @PostMapping("/admin/plugins/{versionId}/disable")
    public Object disable(@PathVariable long versionId, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(governance.withReceipt("VERSION_DISABLE", Long.toString(versionId), body,
                () -> governance.disableVersion(versionId, body)));
    }

    @GetMapping("/admin/plugins/{versionId}/grants")
    public Object listGrants(@PathVariable long versionId,
                             @RequestParam(required = false) String appCode,
                             @RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int pageSize,
                             HttpServletRequest request) {
        requireScopedRead(request);
        return ApiResponse.ok(governance.listGrants(versionId, appCode, page, pageSize));
    }

    @PostMapping("/admin/plugins/{versionId}/grants")
    public Object grants(@PathVariable long versionId, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(governance.withReceipt("GRANT", Long.toString(versionId), body,
                () -> governance.grant(versionId, body)));
    }

    @DeleteMapping("/admin/plugins/grants/{grantId}")
    public Object revoke(
            @PathVariable String grantId,
            @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(governance.withReceipt("REVOKE", grantId, body,
                () -> governance.revoke(grantId, body)));
    }

    private static void requireScopedRead(HttpServletRequest request) {
        Actor actor = Actor.current();
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt token)
                || !"delegated".equals(token.getClaimAsString("authority_mode"))) {
            actor.requireRole("ADMIN");
            return;
        }
        var route = ConsoleReadRoutes.match(request.getMethod(), request.getRequestURI());
        if (route == null) throw new PlatformException(403, "SYS-APP-4031", "插件读取需要已授权的工作区");
        var call = ConsoleReadRoutes.call(new ServiceRoutePolicy(), new SubjectKey(actor.tenantId(), actor.principalId()), route, request);
        var current = AuthorityContext.requireFor(AuthorityContext.current().actor(), call.resource());
        if (!"gateway".equals(current.caller()) || !call.action().equals(current.call().action()))
            throw new PlatformException(403, "SYS-APP-4031", "插件读取需要已授权的工作区");
    }
}
