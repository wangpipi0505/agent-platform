package cn.agentplatform.engine.infra;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.PluginResourceRoutes;
import cn.agentplatform.common.authority.ServiceTicket;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class PluginDispatchGuardTest {
    @Test
    void workloadResolutionBindsTheExactFrozenSelectionAndNeverProjectsAdditionalTools() throws Exception {
        var actor = new Actor("tenant-a", "operator", Set.of("BUILDER"), Map.of());
        var selected = Map.of("pluginCode", "tools", "version", "4", "capabilities", List.of("SKILL:lookup@2"));
        var other = Map.of("pluginCode", "other", "version", "1", "capabilities", List.of("SKILL:unused"));
        var snapshot = Json.tree(Map.of("manifest", Map.of("plugins", List.of(selected, other))));
        String sha = "a".repeat(64);
        var frozen = Json.tree(Map.of("code", "lookup", "version", 2, "contractDigest", sha, "contract", Map.of()));
        var expected = Map.of("tenantId", "tenant-a", "appCode", "app-a", "plugins", List.of(selected),
                "target", Map.of("code", "lookup", "version", 2, "digest", sha));
        var signer = mock(CurrentAuthorityClient.class);
        when(signer.client(PluginResourceRoutes.resolve("tenant-a", "app-a", expected)))
                .thenReturn(new ServiceTicket("frozen-workload-test", Instant.now().plusSeconds(10), null));
        @SuppressWarnings("unchecked")
        ObjectProvider<CurrentAuthorityClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(signer);
        var sent = new AtomicInteger();
        var received = new AtomicReference<JsonNode>();
        var bearer = new AtomicReference<String>();
        var status = new AtomicReference<>("OK");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PluginResourceRoutes.RESOLVE, exchange -> {
            sent.incrementAndGet();
            received.set(Json.read(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
            var data = List.of(Map.of("pluginCode", "tools", "version", "4", "status", status.get()));
            byte[] response = Json.write(Map.of("code", "OK", "data", data)).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        server.start();
        try {
            var guard = new PluginDispatchGuard("http://127.0.0.1:" + server.getAddress().getPort(), provider);
            guard.check(actor, "app-a", snapshot, frozen);
            assertEquals(Json.tree(expected), received.get());
            assertEquals("Bearer frozen-workload-test", bearer.get());
            status.set("NO_AUTH");
            assertEquals("PLUGIN_TOOL_NOT_AUTHORIZED", assertThrows(PlatformException.class,
                    () -> guard.check(actor, "app-a", snapshot, frozen)).code());
            var standalone = Json.tree(Map.of("code", "standalone", "version", 2, "contractDigest", sha));
            guard.check(actor, "app-a", snapshot, standalone);
            assertEquals(2, sent.get());
        } finally {
            server.stop(0);
        }
    }
}
