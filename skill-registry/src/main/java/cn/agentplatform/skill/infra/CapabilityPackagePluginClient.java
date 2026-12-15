package cn.agentplatform.skill.infra;

import cn.agentplatform.common.CapabilityPluginSource;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CapabilityPackageSourceCalls;
import cn.agentplatform.common.authority.CapabilityPackageSourceCalls.Selector;
import cn.agentplatform.common.authority.CurrentAuthorityClient;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;

@Component
public final class CapabilityPackagePluginClient {
    private static final int MAX_BODY = 256 * 1024;
    private static final int TIMEOUT_MS = 2_000;
    private final ObjectProvider<CurrentAuthorityClient> authority;
    private final URI origin;

    public CapabilityPackagePluginClient(ObjectProvider<CurrentAuthorityClient> authority,
            @Value("${agent.services.app:http://127.0.0.1:18081}") String app) {
        this.authority = authority;
        origin = URI.create(app);
        if (!Set.of("http", "https").contains(origin.getScheme()) || origin.getHost() == null
                || origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null
                || !(origin.getPath().isEmpty() || "/".equals(origin.getPath()))) {
            throw new IllegalArgumentException("CAPABILITY_PLUGIN_APP_ORIGIN_INVALID");
        }
    }

    public CapabilityPluginSource read(String tenant, Selector selector) {
        var issuer = authority.getIfAvailable();
        if (issuer == null) throw unavailable();
        // A background job owns the tenant from the claimed PG row. No retained user token is stored on the job.
        var ticket = issuer.client(CapabilityPackageSourceCalls.read(tenant, selector));
        HttpURLConnection connection = null;
        try {
            long deadline = System.nanoTime() + Duration.ofMillis(TIMEOUT_MS).toNanos();
            connection = (HttpURLConnection) origin.resolve(selector.path()).toURL().openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Authorization", "Bearer " + ticket.value());
            int status = connection.getResponseCode();
            if (status == 404) throw new PlatformException(404, "CAPABILITY_PACKAGE_NOT_FOUND", "本租户没有该能力包版本");
            if (status == 409) throw new PlatformException(409, "CAPABILITY_BINDING_REQUIRED", "能力包未完成精确技能解析");
            if (status == 401 || status == 403) {
                throw new PlatformException(403, "CAPABILITY_PLUGIN_SOURCE_DENIED", "能力包目录访问被拒绝");
            }
            if (status != 200 || connection.getContentLengthLong() > MAX_BODY) throw unavailable();
            try (var input = connection.getInputStream(); var output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (count > MAX_BODY - output.size() || System.nanoTime() >= deadline) throw unavailable();
                    output.write(buffer, 0, count);
                }
                return decode(output.toString(StandardCharsets.UTF_8), selector);
            }
        } catch (IOException | IllegalArgumentException failure) {
            throw unavailable();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static CapabilityPluginSource decode(String body, Selector selector) {
        try {
            var result = Json.read(body);
            if (result != null && "OK".equals(result.path("code").textValue()) && result.path("data").isObject()) {
                var data = Json.read(result.path("data").toString(), CapabilityPluginSource.class);
                if (selector.id().equals(data.packageId()) && selector.version().equals(data.version())) return data;
            }
        } catch (PlatformException malformed) {
            throw unavailable();
        }
        throw unavailable();
    }

    private static PlatformException unavailable() {
        return new PlatformException(502, "CAPABILITY_PLUGIN_SOURCE_UNAVAILABLE", "能力包目录暂不可用或返回无效数据");
    }
}
