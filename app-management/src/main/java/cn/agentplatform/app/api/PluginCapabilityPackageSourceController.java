package cn.agentplatform.app.api;

import cn.agentplatform.app.application.PluginCapabilityPackageSources;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.PluginResourceRoutes;
import cn.agentplatform.common.authority.ServiceAuthorization;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PluginCapabilityPackageSourceController {
    private final PluginCapabilityPackageSources packages;

    public PluginCapabilityPackageSourceController(PluginCapabilityPackageSources packages) {
        this.packages = packages;
    }

    @GetMapping("/internal/capability-packages/{packageId}/plugin-source")
    public Object read(@PathVariable String packageId, @RequestParam String version,
                       @RequestParam String tenant, HttpServletRequest request) {
        if (!tenant.matches("[A-Za-z0-9_-]{1,128}") || !packageId.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                || !version.matches("[A-Za-z0-9][A-Za-z0-9._+\\-]{0,63}"))
            throw new PlatformException(400, "INVALID_INPUT", "固定能力包插件来源标识无效");
        ServiceAuthorization.requireWorkloadRequest(request, "skill", PluginResourceRoutes.packageSource(tenant, packageId, version));
        return ApiResponse.ok(packages.read(tenant, packageId, version));
    }
}
