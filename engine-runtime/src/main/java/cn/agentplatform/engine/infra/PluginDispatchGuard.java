package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.PluginResourceRoutes;
import cn.agentplatform.common.authority.PluginToolSelection;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Recheck currently available authority for an already frozen and selected tool. */
@Component
public final class PluginDispatchGuard {
    private final ObjectProvider<CurrentAuthorityClient> authority;
    private final RestClient registry;

    public PluginDispatchGuard(@Value("${agent.services.skill:http://127.0.0.1:18083}") String skillOrigin,
                               ObjectProvider<CurrentAuthorityClient> authority) {
        this.authority = authority;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.registry = RestClient.builder().baseUrl(skillOrigin).requestFactory(factory).build();
    }

    public void check(Actor actor, String appCode, JsonNode snapshot, JsonNode frozenSkill) {
        String code = frozenSkill.path("code").asText();
        if (code.isBlank()) return;
        var definition = frozenSkill.path("contract");
        int version = frozenSkill.path("version").asInt();
        var selections = PluginToolSelection.forTarget(snapshot.path("manifest").path("plugins"), code, version, definition);
        if (selections.isEmpty()) return;
        String digest = frozenSkill.path("contractDigest").asText();
        if (version < 1 || !digest.matches("[a-f0-9]{64}")) throw denied();
        var body = Map.of("tenantId", actor.tenantId(), "appCode", appCode, "plugins", selections,
                "target", Map.of("code", code, "version", version, "digest", digest));
        var call = PluginResourceRoutes.resolve(actor.tenantId(), appCode, body);
        var signer = authority.getIfAvailable();
        if (signer == null) throw denied();
        try {
            var ticket = signer.client(call);
            boolean allowed = Boolean.TRUE.equals(registry.post().uri(PluginResourceRoutes.RESOLVE)
                    .headers(headers -> headers.setBearerAuth(ticket.value())).body(body)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() != 200) return false;
                        byte[] bytes = response.getBody().readNBytes(512 * 1024 + 1);
                        if (bytes.length > 512 * 1024) return false;
                        var envelope = Json.mapper().readTree(bytes);
                        if (envelope == null || !"OK".equals(envelope.path("code").asText())) return false;
                        var facts = envelope.path("data");
                        if (!facts.isArray() || facts.size() != selections.size()) return false;
                        boolean accepted = false;
                        for (int index = 0; index < facts.size(); index++) {
                            var fact = facts.get(index);
                            var selected = selections.get(index);
                            if (!fact.path("pluginCode").asText().equals(selected.get("pluginCode"))
                                    || !fact.path("version").asText().equals(selected.get("version"))) return false;
                            accepted |= "OK".equals(fact.path("status").asText());
                        }
                        return accepted;
                    }));
            if (allowed) return;
        } catch (RestClientException | PlatformException rejected) {
            throw denied();
        }
        throw denied();
    }

    private static PlatformException denied() {
        return new PlatformException(403, "PLUGIN_TOOL_NOT_AUTHORIZED", "固定插件版本或当前授权不允许该技能出站");
    }
}
