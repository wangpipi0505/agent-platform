package cn.agentplatform.app.infra;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.PluginResourceRoutes;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Publication uses the registry's independent current-resolution path for the fixed manifest. */
@Component
public final class PluginRegistryFacts {
    private final RestClient skill;
    private final ObjectProvider<CurrentAuthorityClient> authority;

    public PluginRegistryFacts(@Value("${agent.services.skill:http://127.0.0.1:18083}") String skillOrigin,
                               ObjectProvider<CurrentAuthorityClient> authority) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.skill = RestClient.builder().baseUrl(skillOrigin).requestFactory(factory).build();
        this.authority = authority;
    }

    public JsonNode resolve(String tenant, String appCode, Collection<?> plugins) {
        var client = authority.getIfAvailable();
        if (client == null) throw unavailable();
        var body = Map.of("tenantId", tenant, "appCode", appCode, "plugins", plugins);
        var call = PluginResourceRoutes.resolve(tenant, appCode, body);
        try {
            var ticket = client.client(call);
            return skill.post().uri(PluginResourceRoutes.RESOLVE)
                    .headers(headers -> headers.setBearerAuth(ticket.value())).body(body)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() != 200) throw unavailable();
                        byte[] payload = response.getBody().readNBytes(512 * 1024 + 1);
                        if (payload.length > 512 * 1024) throw unavailable();
                        var envelope = Json.mapper().readTree(payload);
                        if (envelope == null || !"OK".equals(envelope.path("code").asText())
                                || !envelope.path("data").isArray() || envelope.path("data").size() != plugins.size())
                            throw unavailable();
                        return envelope.path("data");
                    });
        } catch (RestClientException | PlatformException unavailable) {
            throw unavailable();
        }
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "PLUGIN_REGISTRY_UNAVAILABLE", "当前插件与授权事实暂不可核验");
    }
}
