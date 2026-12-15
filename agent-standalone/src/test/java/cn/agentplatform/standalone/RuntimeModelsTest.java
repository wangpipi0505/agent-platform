package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.agentplatform.bundle.BundleModels;
import cn.agentplatform.execution.ChatExecution;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeModelsTest {
    @TempDir Path work;

    @Test
    void discoversOnlyTestedConnectionsAndAppliesTheSelectedDefault() throws Exception {
        var first = new AtomicInteger();
        var second = new AtomicInteger();
        try (var initial = model(first); var alternate = model(second)) {
            Path config = createRuntimeConfig();
            var models = runtime(config);
            assertEquals(List.of(), models.list());

            Path proposal = proposal("first", entry("first", initial, "credential.txt"));
            assertEquals(List.of(new RuntimeModels.Choice("first", "first", true)), models.apply(proposal));
            assertEquals(1, first.get());

            proposal = proposal("second", entry("first", initial, "credential.txt") + entry("second", alternate, "credential.txt"));
            assertEquals(List.of(new RuntimeModels.Choice("first", "first", false),
                    new RuntimeModels.Choice("second", "second", true)), models.apply(proposal));
            assertEquals(2, first.get());
            assertEquals(1, second.get());
            assertEquals("local-v12", InstallConfiguration.read(config).tenant());
            models.check();
            assertEquals(2, second.get());
            assertFalse(Files.readString(config).contains("synthetic-test-secret"));
        }
    }

    @Test
    void failedAuthenticationAndIncompatibleCapabilitiesPreserveTheInstalledConfiguration() throws Exception {
        var calls = new AtomicInteger();
        try (var model = model(calls)) {
            var config = createRuntimeConfig();
            var models = runtime(config);
            models.apply(proposal("ready", entry("ready", model, "credential.txt")));
            byte[] accepted = Files.readAllBytes(config);
            Files.writeString(work.resolve("wrong.txt"), "invalid");

            var denied = assertThrows(InstallRejected.class, () -> models.apply(proposal("failed", entry("failed", model, "wrong.txt"))));
            assertEquals("MODEL_AUTH_FAILED", denied.code());
            assertArrayEquals(accepted, Files.readAllBytes(config));
            assertEquals(2, calls.get());

            var wrongCapabilities = entry("limited", model, "credential.txt").replace("[chat, tools]", "[chat]");
            assertThrows(cn.agentplatform.bundle.BundleRejectedException.class, () -> models.apply(proposal("limited", wrongCapabilities)));
            assertArrayEquals(accepted, Files.readAllBytes(config));
            assertEquals(2, calls.get());
            models.check();
            assertEquals(3, calls.get());
        }
    }

    @Test
    void fullRoutesTransientModelFailuresOnlyToCheckedCompatibleConnections() throws Exception {
        var primaryCalls = new AtomicInteger();
        var secondaryCalls = new AtomicInteger();
        var primaryStatus = new AtomicInteger(503);
        try (var primary = model(primaryCalls, primaryStatus); var secondary = model(secondaryCalls, new AtomicInteger(200))) {
            var config = createRuntimeConfig();
            Files.writeString(config, Files.readString(config) + "profile: full\n");
            var models = runtime(config);
            String entries = entry("primary", primary, "credential.txt") + entry("secondary", secondary, "credential.txt");
            var proposed = proposal("primary", entries);
            Files.writeString(proposed, Files.readString(proposed) + "fallbackConnectionIds: [secondary]\n");
            models.apply(proposed);
            var route = models.routing();
            var request = new ChatExecution.ModelRequest("primary", Set.of("chat", "tools"),
                    List.of(Map.of("role", "user", "content", "a stable request")), List.of());
            assertEquals("secondary", route.client().complete(0, request, ignored -> {}).path("actualConnectionId").textValue());
            assertEquals(2, primaryCalls.get());
            assertEquals(2, secondaryCalls.get());

            primaryStatus.set(401);
            assertEquals("MODEL_AUTH_FAILED", assertThrows(InstallRejected.class,
                    () -> route.client().complete(0, request, ignored -> {})).code());
            assertEquals(3, primaryCalls.get());
            assertEquals(2, secondaryCalls.get());

            byte[] saved = Files.readAllBytes(config);
            Files.writeString(proposed, Files.readString(proposed).replace("fallbackConnectionIds: [secondary]",
                    "fallbackConnectionIds: [notRegistered]"));
            assertEquals("MODEL_ROUTE_INVALID", assertThrows(InstallRejected.class, () -> models.apply(proposed)).code());
            assertArrayEquals(saved, Files.readAllBytes(config));
        }
    }

    private Path createRuntimeConfig() throws IOException {
        Files.writeString(work.resolve("credential.txt"), "synthetic-test-secret");
        return Files.writeString(work.resolve("runtime.yaml"), """
                tenant: local-v12
                runtimeRoot: runtime-state
                trust:
                  rootPublicKey: root.pub
                  stateDir: trust
                """);
    }

    private RuntimeModels runtime(Path configuration) {
        var model = BundleModels.read("""
                {"slots":[{"slotId":"primary","requiredCapabilities":["chat","tools"],"minContextTokens":1024}]}
                """.getBytes(StandardCharsets.UTF_8));
        return new RuntimeModels(configuration, model, Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC));
    }

    private Path proposal(String defaultId, String connections) throws IOException {
        return Files.writeString(work.resolve("proposal.yaml"), "defaultConnectionId: " + defaultId + "\nconnections:\n" + connections);
    }

    private static String entry(String id, ModelServer authority, String secretFilename) {
        return """
                  - id: %s
                    displayName: %s
                    protocol: OPENAI_COMPATIBLE
                    endpoint: http://127.0.0.1:%d
                    modelName: fixture
                    secretRef: file:%s
                    enabled: true
                    capabilities: [chat, tools]
                    contextWindow: 32000
                """.formatted(id, id, authority.server().getAddress().getPort(), secretFilename);
    }

    private static ModelServer model(AtomicInteger calls) throws IOException {
        return model(calls, new AtomicInteger(400));
    }

    private static ModelServer model(AtomicInteger calls, AtomicInteger chatStatus) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                if (!"Bearer synthetic-test-secret".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                String submitted = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!submitted.contains("verify_connection")) {
                    int status = chatStatus.get();
                    if (status == 200) {
                        byte[] body = "{\"choices\":[{\"message\":{\"content\":\"known answer\"}}]}".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    } else {
                        exchange.sendResponseHeaders(status, -1);
                    }
                    return;
                }
                respond(exchange);
            }
        });
        server.start();
        return new ModelServer(server);
    }

    private record ModelServer(HttpServer server) implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        byte[] body = """
                {"choices":[{"message":{"tool_calls":[{"function":{"name":"verify_connection","arguments":{"ok":true}}}]}}]}
                """.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }
}
