package cn.agentplatform.skill.api;

import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.skill.application.McpConnectionRegistry;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * MCP 连接档案 API（接口稿 §5.6 MCP 表；主方案 §6.3）。ADMIN 面：连接登记/配置变更
 * （revision 纪律）、按次建连测试（具体失败类别）、发现（完整批次串行发布目录）、
 * 目录与差异查询、差异审核生成技能草稿。发现为同步按次语义（首期），无 202 异步受理。
 */
@RestController
public class McpConnectionController {
    private final McpConnectionRegistry registry;

    public McpConnectionController(McpConnectionRegistry registry) {
        this.registry = registry;
    }

    @PostMapping("/admin/mcp-connections")
    public Object create(@RequestBody Map<String, Object> body) {
        McpConnectionRegistry.requestId(body);
        return ApiResponse.ok(registry.register(body));
    }

    /** 配置变更：端点/凭据/传输任一变更 revision+1（主方案 §6.3 修订绑定纪律）。 */
    @PutMapping("/admin/mcp-connections/{id}")
    public Object update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        McpConnectionRegistry.requestId(body);
        return ApiResponse.ok(registry.updateConfig(id, body));
    }

    @GetMapping("/admin/mcp-connections/{id}")
    public Object get(@PathVariable String id, HttpServletRequest request) {
        String app = workspace(request);
        return ApiResponse.ok(app == null ? registry.connection(id) : registry.workspaceConnection(id, app));
    }

    @PostMapping("/admin/mcp-connections/{id}/test")
    public Object test(@PathVariable String id, @RequestBody Map<String, Object> body) {
        McpConnectionRegistry.requestId(body);
        return ApiResponse.ok(registry.test(id));
    }

    @PostMapping("/admin/mcp-connections/{id}/discover")
    public Object discover(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(registry.discover(id, McpConnectionRegistry.requestId(body)));
    }

    @GetMapping("/admin/mcp-connections/{id}/tools")
    public Object tools(@PathVariable String id, @RequestParam(defaultValue = "false") boolean diff,
            HttpServletRequest request) {
        String app = workspace(request);
        return ApiResponse.ok(app == null ? registry.tools(id, diff) : registry.workspaceTools(id, app));
    }

    @PostMapping("/admin/mcp-connections/{id}/tools/review")
    public Object review(@PathVariable String id, @RequestBody Map<String, Object> body) {
        McpConnectionRegistry.requestId(body);
        return ApiResponse.ok(registry.review(id, body));
    }

    private String workspace(HttpServletRequest request) {
        var actor = Actor.current();
        var route = ConsoleReadRoutes.match(request.getMethod(), request.getRequestURI());
        if (route == null) throw missingScope();
        String app = ConsoleReadRoutes.application(route, request);
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)
                || !"delegated".equals(jwt.getClaimAsString("authority_mode"))) {
            if (app != null) throw missingScope();
            actor.requireRole("ADMIN");
            return null;
        }
        var call = ConsoleReadRoutes.call(new ServiceRoutePolicy(), new SubjectKey(actor.tenantId(), actor.principalId()), route, request);
        var current = AuthorityContext.requireFor(AuthorityContext.current().actor(), call.resource());
        if (!"gateway".equals(current.caller()) || !call.action().equals(current.call().action())) throw missingScope();
        return app;
    }

    private PlatformException missingScope() {
        return new PlatformException(403, "SYS-APP-4031", "读取 MCP 需经过已授权工作区");
    }
}
