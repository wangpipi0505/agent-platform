package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalToolsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String RELEASE = "sha256:" + "1".repeat(64);
    @TempDir Path work;

    @Test
    void scopesToolGrantsToProtectedIngressUserReleaseAndRequest() throws Exception {
        var scope = new ScopedToolGrant.Scope(RELEASE, "Alice", "turn-1", "/v1/apps/app/sessions/s_01/turns");
        var headers = new Headers();
        var payload = JSON.createObjectNode().put("releaseId", scope.releaseId()).put("userKey", scope.userKey())
                .put("requestId", scope.requestId()).put("path", scope.path()).put("expiresAt", NOW.plusSeconds(90).toString());
        payload.putArray("tools").add("query");
        headers.add(ScopedToolGrant.HEADER, encode(payload));

        var grant = ScopedToolGrant.read(headers, true, scope, Set.of("query", "other"), CLOCK);
        assertEquals(Set.of("query"), grant.tools());
        assertEquals("TOOL_GRANT_DENIED", assertThrows(InstallRejected.class,
                () -> grant.require("other", CLOCK)).code());
        assertEquals("TOOL_GRANT_EXPIRED", assertThrows(InstallRejected.class,
                () -> grant.require("query", Clock.offset(CLOCK, Duration.ofSeconds(90)))).code());
        assertEquals(403, assertThrows(RequestRejected.class,
                () -> ScopedToolGrant.read(headers, false, scope, Set.of("query"), CLOCK)).status());
        assertEquals(403, assertThrows(RequestRejected.class, () -> ScopedToolGrant.read(headers, true,
                new ScopedToolGrant.Scope(RELEASE, "alice", scope.requestId(), scope.path()), Set.of("query"), CLOCK)).status());
        assertEquals(403, assertThrows(RequestRejected.class, () -> ScopedToolGrant.read(headers, true,
                new ScopedToolGrant.Scope(RELEASE, "Alice", "other-request", scope.path()), Set.of("query"), CLOCK)).status());
        assertEquals(403, assertThrows(RequestRejected.class, () -> ScopedToolGrant.read(headers, true,
                new ScopedToolGrant.Scope(RELEASE, "Alice", scope.requestId(), "/another/channel"), Set.of("query"), CLOCK)).status());
        assertEquals(Set.of(), ScopedToolGrant.read(new Headers(), false, scope, Set.of("query"), CLOCK).tools());

        headers.add(ScopedToolGrant.HEADER, encode(payload));
        assertEquals(403, assertThrows(RequestRejected.class,
                () -> ScopedToolGrant.read(headers, true, scope, Set.of("query"), CLOCK)).status());
    }

    @Test
    void appliesFrozenMappingsAndSchemasBeforeInvokingOnlyConfiguredEndpoints() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var sent = new AtomicInteger();
        var unsafe = new AtomicInteger();
        server.createContext("/lookup", exchange -> {
            try (exchange) {
                sent.incrementAndGet();
                assertEquals("GET", exchange.getRequestMethod());
                assertEquals("/lookup", exchange.getRequestURI().getRawPath());
                assertEquals("id=43", exchange.getRequestURI().getRawQuery());
                assertEquals("local-only-proof", exchange.getRequestHeaders().getFirst("X-API-Key"));
                var body = (sent.get() == 1 ? "{\"total\":1}" : "{\"wrong\":true}").getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/write", exchange -> {
            try (exchange) {
                unsafe.incrementAndGet();
                exchange.sendResponseHeaders(500, -1);
            }
        });
        server.start();
        try {
            Files.writeString(work.resolve("proof.key"), "local-only-proof");
            var read = JSON.readTree("""
                    {"endpointRef":"tools.query","secretRef":"tools.query","type":"HTTP","invocationKind":"SYNC",
                     "httpMethod":"GET","authScheme":"API_KEY","timeoutMs":3000,"path":"/lookup",
                     "execution":{"readonly":true,"sideEffect":false},"description":"Lookup",
                     "httpMapping":{"path":[],"query":["id"],"body":null},
                     "inputSchema":{"type":"object","properties":{"id":{"type":"integer"}},"required":["id"]},
                     "outputSchema":{"type":"object","properties":{"total":{"type":"integer"}},"required":["total"]}}
                    """);
            var write = JSON.readTree("""
                    {"endpointRef":"tools.write","type":"HTTP","invocationKind":"SYNC","httpMethod":"PUT",
                     "authScheme":"NONE","timeoutMs":3000,"path":"/write","description":"Update",
                     "execution":{"readonly":false,"sideEffect":true},
                     "inputSchema":{"type":"object"},"outputSchema":{"type":"object"}}
                    """);
            var deployed = JSON.createObjectNode();
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            deployed.putObject("query").put("origin", origin).put("secretRef", "file:proof.key");
            deployed.putObject("write").put("origin", origin);
            var tools = LocalTools.read(Map.of("query", read, "write", write), deployed, work);
            assertEquals(Set.of("query"), tools.declarations(Set.of("query")).keySet());
            assertFalse(tools.declarations(Set.of("query")).get("query").toString().contains(origin));
            var query = tools.require("query");
            assertEquals("TOOL_INPUT_SCHEMA_INVALID", assertThrows(InstallRejected.class,
                    () -> query.prepare(JSON.createObjectNode().put("id", "43"))).code());
            assertEquals("TOOL_INPUT_MAPPING_INVALID", assertThrows(InstallRejected.class,
                    () -> query.prepare(JSON.createObjectNode().put("id", 43).put("unused", "value"))).code());
            assertTrue(tools.require("write").sideEffect());
            var data = query.prepare(JSON.createObjectNode().put("id", 43));
            assertEquals(1, query.send(data, null).path("total").asInt());
            assertEquals("TOOL_OUTPUT_SCHEMA_INVALID", assertThrows(InstallRejected.class,
                    () -> query.send(data, null)).code());
            assertEquals(2, sent.get());
            assertEquals(0, unsafe.get());
        } finally {
            server.stop(0);
        }
    }

    private static String encode(JsonNode value) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(value));
    }
}
