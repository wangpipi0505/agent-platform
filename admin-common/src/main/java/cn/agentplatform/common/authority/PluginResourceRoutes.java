package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import java.util.Map;

public final class PluginResourceRoutes {
    public static final String PACKAGE_SOURCE = "/internal/capability-packages/{packageId}/plugin-source";
    public static final String RESOLVE = "/internal/plugins/resolve";

    private PluginResourceRoutes() {}

    public static ServiceCall packageSource(String tenant, String packageId, String version) {
        return new ServiceCall("app", "capability-packages.plugin-source.read",
                binding("capability-package-version", tenant + "/" + packageId + "@" + version,
                        Map.of("tenantId", tenant, "packageId", packageId, "version", version)));
    }

    public static ServiceCall resolve(String tenant, String appCode, Object request) {
        return new ServiceCall("skill", "plugins.resolve", binding("plugin-resolution", tenant + "/" + appCode, request));
    }

    private static ResourceBinding binding(String kind, String id, Object material) {
        return new ResourceBinding(kind, id, Digest.sha256(Json.canonical(material)));
    }
}
