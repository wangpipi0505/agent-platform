package cn.agentplatform.app.api;

import cn.agentplatform.app.infra.CapabilityPackageQueryRepository;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CapabilityPackageSourceCalls;
import cn.agentplatform.common.authority.ServiceAuthorization;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Worker-only read. The tenant comes from the exact verified workload resource. */
@RestController
public final class CapabilityPackagePluginSourceController {
    private final CapabilityPackageQueryRepository packages;

    public CapabilityPackagePluginSourceController(CapabilityPackageQueryRepository packages) {
        this.packages = packages;
    }

    @GetMapping("/internal/capability-packages/{packageId}/plugin-source")
    public Object pluginSource(@PathVariable String packageId, HttpServletRequest request) {
        var call = ServiceAuthorization.requireWorkloadRequest(request, "skill");
        var version = request.getParameterValues("version");
        if (version == null || version.length != 1 || request.getParameterMap().size() != 1) {
            throw new PlatformException(400, "INVALID_CAPABILITY_PLUGIN_SOURCE", "能力包来源须指定单个版本参数");
        }
        var selector = new CapabilityPackageSourceCalls.Selector(packageId, version[0]);
        var tenant = CapabilityPackageSourceCalls.tenant(call, selector);
        return ApiResponse.ok(packages.pluginSource(tenant, selector));
    }
}
