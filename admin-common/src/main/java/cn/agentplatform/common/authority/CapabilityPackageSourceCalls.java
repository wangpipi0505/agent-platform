package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;

import java.util.List;

/** Binds a discovery worker's read to one tenant and one immutable EX-10 package version. */
public final class CapabilityPackageSourceCalls {
    public static final String ACTION = "capability-packages.plugin-source.read";
    private static final String KIND = "capability-package-plugin-source";

    private CapabilityPackageSourceCalls() {}

    public record Selector(String id, String version) {
        public Selector {
            if (id == null || !id.matches("[a-z][a-z0-9-]{2,63}") || version == null || version.length() > 64
                    || !version.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) {
                throw new PlatformException(400, "INVALID_CAPABILITY_PLUGIN_SOURCE", "能力包来源须指定包名和固定三段版本");
            }
        }

        public String path() {
            return "/internal/capability-packages/" + id + "/plugin-source?version=" + version;
        }
    }

    public static Selector selector(String location) {
        if (location == null || location.length() > 129) throw invalidSelector();
        var parts = location.split("@", -1);
        if (parts.length != 2) throw invalidSelector();
        return new Selector(parts[0], parts[1]);
    }

    public static ServiceCall read(String tenant, Selector selector) {
        if (tenant == null || tenant.isBlank() || tenant.length() > 128) throw AuthorityProtocol.denied();
        var digest = Digest.sha256(Json.canonical(List.of(KIND, tenant, selector.id(), selector.version())));
        return new ServiceCall("app", ACTION, new ResourceBinding(KIND, tenant, digest));
    }

    public static String tenant(ServiceCall verifiedCall, Selector selector) {
        var tenant = verifiedCall.resource().id();
        AuthorityProtocol.same(read(tenant, selector), verifiedCall);
        return tenant;
    }

    private static PlatformException invalidSelector() {
        return new PlatformException(400, "INVALID_CAPABILITY_PLUGIN_SOURCE", "能力包来源须使用 packageId@packageVersion");
    }
}
