package cn.agentplatform.skill.api;

import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.skill.application.PluginResolution;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Internal read-only resolution over the current authoritative plugin and grant snapshot. */
@RestController
public final class PluginResolveController {
    private final PluginResolution resolution;

    public PluginResolveController(PluginResolution resolution) {
        this.resolution = resolution;
    }

    @PostMapping("/internal/plugins/resolve")
    public Object resolve(@RequestBody JsonNode request) {
        var authority = AuthorityContext.current();
        if (request == null || !request.isObject()) {
            throw new PlatformException(400, "INVALID_PLUGIN_RESOLVE", "插件解析需要 JSON 请求对象");
        }
        return ApiResponse.ok(resolution.resolve(authority, Json.read(request.toString(), PluginResolution.Request.class)));
    }
}
