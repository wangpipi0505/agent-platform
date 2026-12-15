package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleVerifier;
import cn.agentplatform.execution.FrozenFlowExecution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RuntimePlanningTest {
    private static final String RELEASE = "sha256:" + "a".repeat(64);
    private static final String DIGEST = "sha256:" + "b".repeat(64);
    private static final String PATH = "/v1/apps/proof/tasks";
    private static final String USER = "allowed";
    private static final String HOST_KEY = "local-proof-host-key";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    @TempDir Path work;

    @Test
    @Timeout(10)
    void frozenNodeToolIsExecutableWithoutMakingItAvailableToTheChildModel() throws Exception {
        var receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var toolRequests = new AtomicInteger();
        receiver.createContext("/status", request -> {
            try (request) {
                toolRequests.incrementAndGet();
                var output = "{\"count\":7}".getBytes(UTF_8);
                request.sendResponseHeaders(200, output.length);
                request.getResponseBody().write(output);
            }
        });
        receiver.start();
        try {
            var contract = JSON.readTree("""
                    {"endpointRef":"tools.status","type":"HTTP","invocationKind":"SYNC","httpMethod":"GET",
                     "path":"/status","authScheme":"NONE","execution":{"readonly":true,"sideEffect":false},
                     "inputSchema":{"type":"object","maxProperties":0},"outputSchema":{"type":"object"}}
                    """);
            var settings = JSON.createObjectNode();
            settings.putObject("status").put("origin", "http://127.0.0.1:" + receiver.getAddress().getPort());
            var tools = LocalTools.read(Map.of("status", contract), settings, work);
            var graph = JSON.readTree("""
                    {"definitionVersion":"1.0","trigger":"TASK","entry":"start",
                     "inputs":[],"outputs":[{"name":"count","from":"${lookup.output.count}"},
                                             {"name":"answer","from":"${child.output.text}"}],
                     "nodes":[{"id":"start","type":"START"},{"id":"lookup","type":"SKILL",
                               "skillRef":{"code":"status","version":1}},
                              {"id":"child","type":"AGENT"},{"id":"end","type":"END"}],
                     "edges":[{"from":"start","to":"lookup"},{"from":"lookup","to":"child"},{"from":"child","to":"end"}],
                     "joins":[],"executionRules":{"parallel":false,"maxParallel":1,"cyclesForbidden":true}}
                    """);
            var execution = new RuntimeExecution("Frozen system", "primary", Set.of("chat", "tools"), tools,
                    Map.of("status", new BundleVerifier.SkillIdentity("status", 1, DIGEST)), (round, request, output) -> {
                        assertEquals(1, toolRequests.get());
                        assertTrue(request.tools().isEmpty(), "a graph-only tool must not be advertised to the child model");
                        var response = JSON.createObjectNode().put("text", "done");
                        response.putArray("toolCalls");
                        return response;
                    }, CLOCK, (context, tool, arguments, id) -> {
                        throw new AssertionError("A readonly tool cannot enter write confirmation");
                    }, new RuntimeExecution.Signals() {}, FrozenFlowExecution.compile(graph), graph, null, Set.of("status"));
            var context = new RuntimeExecution.Context(RELEASE, USER, "session", "run", 1,
                    new ScopedToolGrant(Set.of("status"), Map.of(), NOW.plusSeconds(90)));
            var history = List.<Map<String, Object>>of(Map.of("role", "user", "content", "{}"));
            var plan = execution.propose(context, history);
            assertEquals("status", plan.path("tools").path(0).textValue());
            assertEquals(0, toolRequests.get());
            var result = JSON.readTree(execution.executePlan(context, history, plan));
            assertEquals(7, result.path("count").intValue());
            assertEquals("done", result.path("answer").textValue());
            assertEquals(1, toolRequests.get());
        } finally {
            receiver.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto", "confirm"})
    @Timeout(20)
    void runsOnlyTheFrozenApprovedToolPlan(String mode) throws Exception {
        var receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var toolRequests = new AtomicInteger();
        var modelRequests = new AtomicInteger();
        receiver.createContext("/status", request -> {
            try (request) {
                toolRequests.incrementAndGet();
                byte[] output = "{\"count\":7}".getBytes(UTF_8);
                request.sendResponseHeaders(200, output.length);
                request.getResponseBody().write(output);
            }
        });
        receiver.start();
        try {
            var signedContract = JSON.readTree("""
                    {"endpointRef":"tools.status","type":"HTTP","invocationKind":"SYNC","httpMethod":"GET",
                     "path":"/status","authScheme":"NONE","execution":{"readonly":true,"sideEffect":false},
                     "inputSchema":{"type":"object","maxProperties":0},
                     "outputSchema":{"type":"object","properties":{"count":{"type":"integer"}},"required":["count"]}}
                    """);
            var settings = JSON.createObjectNode();
            settings.putObject("status").put("origin", "http://127.0.0.1:" + receiver.getAddress().getPort());
            var tools = LocalTools.read(Map.of("status", signedContract), settings, work);
            var flow = new RuntimeExecution("Frozen system", "primary", Set.of("chat", "tools"), tools,
                    Map.of("status", new BundleVerifier.SkillIdentity("status", 1, DIGEST)), (round, request, output) -> {
                        modelRequests.incrementAndGet();
                        if (round == 0) {
                            assertEquals("status", request.tools().getFirst().path("function").path("name").asText());
                            var proposal = JSON.createObjectNode().put("text", "");
                            proposal.putArray("toolCalls").addObject().put("name", "status").put("id", "call-1")
                                    .putObject("arguments");
                            return proposal;
                        }
                        assertTrue(request.tools().isEmpty());
                        assertEquals("tool", request.messages().getLast().get("role"));
                        var answer = JSON.createObjectNode().put("text", "Count is 7");
                        answer.putArray("toolCalls");
                        return answer;
                    }, CLOCK, (context, tool, arguments, id) -> {
                        throw new AssertionError("A readonly tool cannot enter write confirmation");
                    }, new RuntimeExecution.Signals() {});
            Files.writeString(work.resolve("host.key"), HOST_KEY);
            var guard = HostAccess.read(JSON.readTree("{\"sharedKeyRef\":\"file:host.key\"}"), work);
            var state = new SessionState(work.resolve("state.sqlite"), "local",
                    new BundleVerifier.AppInfo("proof", "Proof", 1, "CHAT", "Frozen system", 24, 6),
                    RELEASE, DIGEST, CLOCK);
            var listener = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var assets = new LocalSessionAssets(work.resolve("state.sqlite"), "local", "proof", CLOCK);
            try (var runtime = new RuntimeHttp(listener, guard, state, "proof", "model-proof", DIGEST, mode, flow, CLOCK,
                    null, assets, ignored -> {}); var client = HttpClient.newHttpClient()) {
                runtime.start();
                String origin = "http://127.0.0.1:" + runtime.port();
                var accepted = body(send(client, origin, PATH, USER, """
                        {"mode":"AGENT","goal":"read status","requestId":"req-1"}
                        """, true), 200);
                String run = "/v1/runs/" + accepted.path("runId").asText();
                if ("confirm".equals(mode)) {
                    JsonNode plan = until(client, origin, run + "/plan", "PENDING", "state");
                    String digest = plan.path("planDigest").asText();
                    assertEquals("skill:status@1#" + DIGEST.substring(7),
                            plan.path("proposal").path("steps").path(0).path("targetRef").asText());
                    assertEquals(0, toolRequests.get());
                    body(send(client, origin, run + "/plan", "other", null, false), 404);
                    String decision = "{\"planDigest\":\"" + digest + "\",\"approve\":true}";
                    body(send(client, origin, run + "/plan/confirm", USER, decision, false), 403);
                    body(send(client, origin, run + "/plan/confirm", USER,
                            decision.replace(digest, DIGEST), true), 409);
                    assertEquals(0, toolRequests.get());
                    assertEquals("APPROVED", body(send(client, origin, run + "/plan/confirm", USER, decision, true), 200)
                            .path("state").asText());
                    body(send(client, origin, run + "/plan/confirm", USER, decision, true), 200);
                }
                JsonNode finished = until(client, origin, run, "SUCCEEDED", "status");
                assertEquals(RELEASE, finished.path("releaseId").asText());
                assertEquals(1, toolRequests.get());
                assertEquals(2, modelRequests.get());
                var task = body(send(client, origin, "/v1/tasks/" + accepted.path("taskId").asText() + "/result",
                        USER, null, false), 200);
                assertEquals("Count is 7", task.path("result").path("text").asText());
                var attachment = task.path("artifacts").path(0);
                String artifactPath = attachment.path("downloadPath").asText();
                var downloaded = send(client, origin, artifactPath, USER, null, false);
                assertEquals(200, downloaded.statusCode());
                assertEquals(attachment.path("digest").asText(),
                        ConfirmedWrites.digest(downloaded.body().getBytes(UTF_8)).substring(7));
                assertEquals("Count is 7", JSON.readTree(downloaded.body()).path("text").asText());
                body(send(client, origin, artifactPath, "other", null, false), 404);
                String chat = "/v1/apps/proof/sessions";
                String chatId = body(send(client, origin, chat, USER, "{}", false), 200).path("sessionId").asText();
                assertEquals(0, body(send(client, origin, chat + "/" + chatId + "/memory/search?query=Count", USER, null, false), 200)
                        .path("items").size());
                body(send(client, origin, chat + "/" + chatId + "/memory/search?query=Count", "other", null, false), 404);
            }
        } finally {
            receiver.stop(0);
        }
    }

    private static JsonNode until(HttpClient client, String origin, String path, String expected, String field) throws Exception {
        JsonNode observed = null;
        for (int attempt = 0; attempt < 80; attempt++) {
            var reply = send(client, origin, path, USER, null, false);
            if (reply.statusCode() == 200) {
                observed = body(reply, 200);
                if (expected.equals(observed.path(field).asText())) return observed;
            }
            Thread.sleep(25);
        }
        assertNotNull(observed, path);
        assertEquals(expected, observed.path(field).asText(), path);
        return observed;
    }

    private static HttpResponse<String> send(HttpClient client, String origin, String path, String user,
                                             String request, boolean mayCall) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(origin + path)).header("X-User-Key", user)
                .header("X-Agent-Access-Key", HOST_KEY);
        if (request != null) builder.POST(HttpRequest.BodyPublishers.ofString(request));
        if (mayCall) {
            var grant = JSON.createObjectNode().put("releaseId", RELEASE).put("userKey", user).put("path", path)
                    .put("requestId", "req-1").put("expiresAt", NOW.plusSeconds(120).toString());
            grant.putArray("tools").add("status");
            builder.header(ScopedToolGrant.HEADER, Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(JSON.writeValueAsBytes(grant)));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode body(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body()).path("data");
    }
}
