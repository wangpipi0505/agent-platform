package cn.agentplatform.skill.infra;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import cn.agentplatform.common.Json;
import cn.agentplatform.skill.infra.McpTransport.McpTransportFailure;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Real loopback HTTP wire peer with no app or transport mocks. */
class McpStreamableHttpTest {
    private static final Map<String, Object> INPUT = Map.of("type", "object", "required", List.of("value"),
            "properties", Map.of("value", Map.of("type", "integer")));
    private static final Map<String, Object> OUTPUT = Map.of("type", "object", "required", List.of("echo"),
            "properties", Map.of("echo", Map.of("type", "integer")));

    @ParameterizedTest
    @ValueSource(strings = {"2025-06-18", "2025-03-26"})
    void negotiatesUsesOneSessionAndSendsTheToolOnce(String negotiated) throws Exception {
        try (var peer = new Peer(negotiated, true)) {
            var raw = invoke(peer, false);
            assertEquals(7, raw.structured().path("echo").asInt());
            assertEquals(List.of("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call", "DELETE"),
                    peer.methods);
            assertEquals(List.of("2025-06-18"), peer.initialVersions);
            assertEquals(List.of(negotiated, negotiated, negotiated, negotiated, negotiated), peer.versions);
            assertTrue(peer.violations.isEmpty(), peer.violations.toString());
            assertEquals("echo", peer.arguments.get().path("name").asText());
            assertEquals(7, peer.arguments.get().path("arguments").path("value").asInt());
        }
    }

    @Test
    void acceptsStatelessServerAndPreservesBothSchemas() throws Exception {
        try (var peer = new Peer("2025-06-18", false)) {
            var result = new McpAdapter().discover(contract(peer, false));
            assertEquals("2025-06-18", result.get("protocolVersion"));
            var tools = Json.tree(result.get("tools"));
            assertEquals(2, tools.size());
            assertEquals(Json.tree(INPUT), tools.get(1).path("inputSchema"));
            assertEquals(Json.tree(OUTPUT), tools.get(1).path("outputSchema"));
            assertEquals(List.of("initialize", "notifications/initialized", "tools/list", "tools/list"), peer.methods);
            assertTrue(peer.violations.isEmpty(), peer.violations.toString());
        }
    }

    @Test
    void wrongTransportVersionDoesNotFallBackOrCallTool() throws Exception {
        try (var peer = new Peer("2024-11-05", false)) {
            var failure = assertThrows(McpTransportFailure.class, () -> new McpAdapter().discover(contract(peer, false)));
            assertEquals("PROTOCOL_ERROR", failure.category());
            assertEquals(List.of("initialize"), peer.methods);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    void authenticationFailuresStayDistinguishableFromProtocolErrors(int status) throws Exception {
        try (var peer = new Peer("2025-06-18", false)) {
            peer.rejectedStatus = status;
            var failure = assertThrows(McpTransportFailure.class, () -> new McpAdapter().discover(contract(peer, false)));
            assertEquals("AUTH_FAILED", failure.category());
            assertEquals(List.of("initialize"), peer.methods);
        }
    }

    @Test
    void initializedServerMayDeclareAnEmptyDirectory() throws Exception {
        try (var peer = new Peer("2025-06-18", false)) {
            peer.emptyDirectory = true;
            var discovery = new McpAdapter().discover(contract(peer, false));
            assertEquals(0, Json.tree(discovery.get("tools")).size());
            assertEquals(List.of("initialize", "notifications/initialized", "tools/list"), peer.methods);
        }
    }

    @Test
    void aDelayedHandshakeIsBoundedByTheOperationDeadline() throws Exception {
        try (var peer = new Peer("2025-06-18", false)) {
            peer.blockNextInitialize = new CountDownLatch(1);
            var request = contract(peer, false);
            request.put("timeoutMs", 200);
            var failure = assertThrows(McpTransportFailure.class, () -> new McpAdapter().discover(request));
            assertEquals("TIMEOUT", failure.category());
            assertEquals(List.of("initialize"), peer.methods);
        }
    }

    @Test
    void refusedLocalEndpointIsReportedAsUnreachable() throws Exception {
        try (var peer = new Peer("2025-06-18", false); var noListener = new ServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"))) {
            // Keep the port reserved until we obtain it, then exercise an actual refused connect.
            int port = noListener.getLocalPort();
            noListener.close();
            var request = contract(peer, false);
            request.put("endpoint", "http://127.0.0.1:" + port + "/mcp");
            var failure = assertThrows(McpTransportFailure.class, () -> new McpAdapter().discover(request));
            assertEquals("UNREACHABLE", failure.category());
            assertTrue(peer.methods.isEmpty());
        }
    }

    @Test
    void lostBusinessReplyIsUnknownAndNeverResent() throws Exception {
        try (var peer = new Peer("2025-06-18", true)) {
            peer.dropCall = true;
            var failure = assertThrows(SkillAdapters.Failure.class, () -> invoke(peer, true));
            assertEquals("RESULT_UNKNOWN", failure.semantic);
            assertTrue(failure.unknown);
            assertEquals(1, peer.methods.stream().filter("tools/call"::equals).count());
        }
    }

    private static SkillAdapters.Raw invoke(Peer peer, boolean write) {
        var adapters = new SkillAdapters(mock(ArtifactStore.class), mock(AlgorithmAdapter.class));
        return adapters.invoke(contract(peer, write), Map.of("value", 7), "stable-key", 1, false, "r_mcp", 1);
    }

    private static Map<String, Object> contract(Peer peer, boolean write) {
        var body = new LinkedHashMap<String, Object>();
        body.put("type", "MCP");
        body.put("endpoint", peer.url());
        body.put("mcpBinding", Map.of("transport", "STREAMABLE_HTTP"));
        body.put("toolName", "echo");
        body.put("timeoutMs", 2400);
        body.put("inputSchema", INPUT);
        body.put("outputSchema", OUTPUT);
        body.put("outputMaxBytes", 32768);
        body.put("execution", Map.of("sideEffect", write, "readonly", !write));
        return body;
    }

    static final class Peer implements AutoCloseable {
        final HttpServer server;
        final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        final String negotiated;
        final String sessionId;
        final List<String> methods = new CopyOnWriteArrayList<>();
        final List<String> initialVersions = new CopyOnWriteArrayList<>();
        final List<String> versions = new CopyOnWriteArrayList<>();
        final List<String> violations = new CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicReference<JsonNode> arguments = new java.util.concurrent.atomic.AtomicReference<>();
        volatile boolean dropCall;
        volatile boolean emptyDirectory;
        volatile int rejectedStatus;
        volatile Map<String, Object> outputSchema = OUTPUT;
        volatile CountDownLatch blockNextInitialize;
        volatile CountDownLatch initializeBlocked;

        Peer(String negotiated, boolean stateful) throws IOException {
            this.negotiated = negotiated;
            sessionId = stateful ? UUID.randomUUID().toString() : null;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/mcp", this::handle);
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if ("DELETE".equals(exchange.getRequestMethod())) {
                    methods.add("DELETE");
                    checkSession(exchange);
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
                if (!"POST".equals(exchange.getRequestMethod())) {
                    methods.add(exchange.getRequestMethod());
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                JsonNode request = Json.mapper().readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                methods.add(method);
                if (rejectedStatus != 0) {
                    exchange.sendResponseHeaders(rejectedStatus, -1);
                    return;
                }
                var accept = exchange.getRequestHeaders().getFirst("Accept");
                if (accept == null || !accept.contains("application/json") || !accept.contains("text/event-stream"))
                    violations.add("POST response media types missing");
                if (!"initialize".equals(method)) checkSession(exchange);
                switch (method) {
                    case "initialize" -> {
                        initialVersions.add(request.path("params").path("protocolVersion").asText());
                        var block = blockNextInitialize;
                        if (block != null) {
                            blockNextInitialize = null;
                            if (initializeBlocked != null) initializeBlocked.countDown();
                            try {
                                block.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                        if (exchange.getRequestHeaders().containsKey("Mcp-Session-Id"))
                            violations.add("initialize carried an old session");
                        if (sessionId != null) exchange.getResponseHeaders().set("Mcp-Session-Id", sessionId);
                        reply(exchange, request, Map.of("protocolVersion", negotiated,
                                "serverInfo", Map.of("name", "loopback-mcp", "version", "1"),
                                "capabilities", Map.of("tools", Map.of())), false);
                    }
                    case "notifications/initialized" -> exchange.sendResponseHeaders(202, -1);
                    case "tools/list" -> {
                        if (emptyDirectory) {
                            reply(exchange, request, Map.of("tools", List.of()), false);
                        } else if (request.path("params").path("cursor").isMissingNode()) {
                            reply(exchange, request, Map.of("tools", List.of(Map.of("name", "status",
                                    "inputSchema", Map.of("type", "object"))), "nextCursor", "page-2"), true);
                        } else {
                            if (!"page-2".equals(request.path("params").path("cursor").asText()))
                                violations.add("wrong cursor");
                            reply(exchange, request, Map.of("tools", List.of(Map.of("name", "echo",
                                    "inputSchema", INPUT, "outputSchema", outputSchema))), false);
                        }
                    }
                    case "tools/call" -> {
                        arguments.set(request.path("params"));
                        if (dropCall) send(exchange, "text/event-stream", ": reply deliberately disconnected\r\n\r\n");
                        else reply(exchange, request, Map.of("structuredContent", Map.of("echo", 7),
                                "content", List.of(Map.of("type", "text", "text", "echo completed"))), true);
                    }
                    default -> exchange.sendResponseHeaders(400, -1);
                }
            }
        }

        private void checkSession(HttpExchange exchange) {
            String version = exchange.getRequestHeaders().getFirst("Mcp-Protocol-Version");
            versions.add(version == null ? "missing" : version);
            if (!java.util.Objects.equals(sessionId, exchange.getRequestHeaders().getFirst("Mcp-Session-Id")))
                violations.add("wrong session header");
        }

        private static void reply(HttpExchange exchange, JsonNode request, Object result, boolean sse) throws IOException {
            String rpc = Json.write(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
            if (sse) {
                var lines = new ArrayList<String>();
                lines.add(": keepalive");
                lines.add("");
                lines.add("event: message");
                lines.add("data: " + rpc);
                lines.add("");
                lines.add("");
                send(exchange, "text/event-stream", String.join("\r\n", lines));
            } else send(exchange, "application/json", rpc);
        }

        private static void send(HttpExchange exchange, String contentType, String text) throws IOException {
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }

        @Override
        public void close() {
            server.stop(0);
            workers.shutdownNow();
        }
    }
}
