package cn.agentplatform.skill.api;

import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.PluginResourceRoutes;
import cn.agentplatform.common.authority.ServiceAuthorization;
import cn.agentplatform.skill.application.PluginCapabilityResolver;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PluginCapabilityController {
    private final PluginCapabilityResolver resolver;

    public PluginCapabilityController(PluginCapabilityResolver resolver) {
        this.resolver = resolver;
    }

    @PostMapping("/internal/plugins/resolve")
    public Object resolve(@RequestBody JsonNode body, HttpServletRequest request) {
        String tenant = body.path("tenantId").asText();
        String appCode = body.path("appCode").asText();
        if (!tenant.matches("[A-Za-z0-9_-]{1,128}") || !appCode.matches("[A-Za-z][A-Za-z0-9_-]{0,63}"))
            throw new PlatformException(400, "INVALID_PLUGIN_REQUEST", "插件解析缺少工作区编码");
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)
                || jwt.getClaimAsString("caller") == null || !Set.of("app", "engine").contains(jwt.getClaimAsString("caller")))
            throw new PlatformException(403, "SYS-APP-4031", "当前调用方不能读取插件资源");
        ServiceAuthorization.requireWorkloadRequest(request, jwt.getClaimAsString("caller"),
                PluginResourceRoutes.resolve(tenant, appCode, body));
        return ApiResponse.ok(resolver.resolvePlugins(tenant, appCode, body.path("plugins"), body.path("target")));
    }
}
