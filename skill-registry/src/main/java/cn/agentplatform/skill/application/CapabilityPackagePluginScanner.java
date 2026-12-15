package cn.agentplatform.skill.application;

import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CapabilityPackageSourceCalls;
import cn.agentplatform.skill.infra.CapabilityPackagePluginClient;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public final class CapabilityPackagePluginScanner implements PluginSourceScanner {
    static final String CAPABILITY_PACKAGE = "CAPABILITY_PACKAGE";
    private final CapabilityPackagePluginClient client;
    private final boolean demo;
    private final boolean legacyDevelopment;

    public CapabilityPackagePluginScanner(CapabilityPackagePluginClient client,
            @Value("${agent.demo-mode:false}") boolean demo,
            @Value("${agent.security.mode:dev-hmac}") String mode) {
        this.client = client;
        this.demo = demo;
        legacyDevelopment = "dev-hmac".equals(mode);
    }

    @Override
    public List<DiscoveredPlugin> scan(String tenant, long sourceId, String sourceType, String location, long batchNo) {
        boolean fixedPackage = CAPABILITY_PACKAGE.equals(sourceType);
        boolean demoSource = location.startsWith("demo://") || location.startsWith("fixture://");
        if ((demo && demoSource) || (legacyDevelopment && !fixedPackage)) {
            return new DemoPluginSourceScanner().scan(tenant, sourceId, sourceType, location, batchNo);
        }
        if (!fixedPackage) {
            throw new PlatformException(409, "PLUGIN_SOURCE_ADAPTER_UNAVAILABLE", "此部署尚未启用该来源类型的扫描适配器");
        }
        var source = client.read(tenant, CapabilityPackageSourceCalls.selector(location));
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("pluginCode", source.packageId());
        manifest.put("version", source.version());
        manifest.put("sourceType", CAPABILITY_PACKAGE);
        manifest.put("packageVersionId", source.packageVersionId());
        manifest.put("packageSha256", source.sha256());
        manifest.put("skills", source.skills());
        List<Map<String, Object>> capabilities = source.skills().stream()
                .map(skill -> Map.<String, Object>of("type", "SKILL", "ref", skill.code() + "@" + skill.version(),
                        "digest", skill.sha256()))
                .toList();
        return List.of(new DiscoveredPlugin(source.packageId(), source.packageId(), source.version(), manifest, capabilities));
    }
}
