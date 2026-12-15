package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class RuntimeHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path work;

    @Test
    @Timeout(15)
    void isolatesSessionsAndRunsByUserAndResumesSseAtTheExclusiveCursor() throws Exception {
        var config = HostAccess.read(JSON.readTree("{}"), work);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var app = new BundleVerifier.AppInfo("test-app", "Test App", 3, "CHAT", "Test", 24, 20);
        var state = new SessionState(work.resolve("state.sqlite"), "test-tenant", app, "release-test", Clock.systemUTC());
        var dispatch = new AtomicInteger();
        var observed = new CountDownLatch(1);
        try (var runtime = new RuntimeHttp(server, config, state, app.code(), "local-fixture", "config-test", true, messages -> {
            assertEquals("synthetic question", messages.getLast().get("content"));
            dispatch.incrementAndGet();
            observed.countDown();
            return "synthetic reply";
        })) {
            runtime.start();
            String base = "http://127.0.0.1:" + runtime.port();
            String sessions = base + "/v1/apps/test-app/sessions";
            try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
                assertEquals(400, client.send(request(sessions, null).POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());

                String first = post(client, sessions, "Alice", "").path("sessionId").textValue();
                String second = post(client, sessions, "alice", "").path("sessionId").textValue();
                assertFalse(first.equals(second));
                assertEquals(404, client.send(request(sessions + "/" + first, "alice").GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());
                var listing = client.send(request(sessions + "?mine=true", "Alice").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(first, body(listing).path("sessions").path(0).path("sessionId").asText());
                assertEquals(1, body(listing).path("sessions").size());

                var turns = sessions + "/" + first + "/turns";
                var input = "{\"requestId\":\"turn1\",\"inputs\":{\"message\":\"synthetic question\"}}";
                String runId = post(client, turns, "Alice", input).path("runId").textValue();
                assertTrue(observed.await(3, TimeUnit.SECONDS));
                assertEquals(runId, post(client, turns, "Alice", input).path("runId").textValue());
                String runs = base + "/v1/runs/" + runId;
                assertEquals(404, client.send(request(runs, "alice").GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());

                String stream = sessions + "/" + first + "/events/stream";
                assertEquals(404, client.send(request(stream, "alice").GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());
                List<String> events = new ArrayList<>();
                var connected = client.send(request(stream, "Alice").header("Last-Event-ID", "2").GET().build(),
                        HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, connected.statusCode());
                try (var reader = new BufferedReader(new InputStreamReader(connected.body(), StandardCharsets.UTF_8))) {
                    for (String line; (line = reader.readLine()) != null; ) {
                        if (line.startsWith("id: ") || line.startsWith("event: ") || line.startsWith("data: ")) events.add(line);
                        if (events.size() == 6) break;
                    }
                }
                assertEquals(List.of("id: 3", "event: assistant/message", "id: 4", "event: turn/end"),
                        events.stream().filter(line -> !line.startsWith("data: ")).toList());
                assertTrue(events.get(2).contains("synthetic reply"));
                var ownerRun = client.send(request(runs, "Alice").GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals("SUCCEEDED", body(ownerRun).path("status").asText());
                assertEquals(1, dispatch.get());
            }
        }
    }

    @Test
    @Timeout(15)
    void bindsTaskRetriesResultsAndEventsToTheSameHostUser() throws Exception {
        var config = HostAccess.read(JSON.readTree("{}"), work);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var app = new BundleVerifier.AppInfo("test-app", "Test App", 3, "CHAT", "Test", 24, 20);
        var state = new SessionState(work.resolve("tasks.sqlite"), "test-tenant", app, "release-test", Clock.systemUTC());
        var dispatched = new AtomicInteger();
        try (var runtime = new RuntimeHttp(server, config, state, app.code(), "local-fixture", "config-test", true, messages -> {
            assertEquals("synthetic goal", messages.getLast().get("content"));
            dispatched.incrementAndGet();
            return "synthetic task result";
        })) {
            runtime.start();
            String origin = "http://127.0.0.1:" + runtime.port();
            String tasks = origin + "/v1/apps/test-app/tasks";
            String request = "{\"mode\":\"AGENT\",\"requestId\":\"req-1\",\"goal\":\"synthetic goal\"}";
            try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
                var accepted = post(client, tasks, "Alice", request);
                String id = accepted.path("taskId").asText();
                assertEquals("AGENT", accepted.path("mode").asText());
                assertEquals("release-test", accepted.path("releaseId").asText());
                assertEquals(id, post(client, tasks, "Alice", request).path("taskId").asText());
                assertEquals(409, client.send(request(tasks, "Alice").POST(HttpRequest.BodyPublishers.ofString(
                        request.replace("synthetic goal", "changed goal"))).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());
                assertEquals(403, client.send(request(tasks, "Alice").POST(HttpRequest.BodyPublishers.ofString(
                        request.replace("}", ",\"toolPolicy\":{\"allowedToolRefs\":[\"unsafe\"]}}"))).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());
                assertEquals(0, body(client.send(request(tasks, "alice").GET().build(),
                        HttpResponse.BodyHandlers.ofString())).path("total").asInt(-1));
                assertEquals(id, body(client.send(request(tasks, "Alice").GET().build(),
                        HttpResponse.BodyHandlers.ofString())).path("tasks").path(0).path("taskId").asText());
                assertEquals(0, body(client.send(request(origin + "/v1/apps/test-app/sessions?mine=true", "Alice").GET().build(),
                        HttpResponse.BodyHandlers.ofString())).path("sessions").size());
                String task = origin + "/v1/tasks/" + id;
                for (String leaf : List.of("", "/result", "/events", "/events/stream")) {
                    assertEquals(404, client.send(request(task + leaf, "alice").GET().build(),
                            HttpResponse.BodyHandlers.discarding()).statusCode());
                }
                JsonNode result = null;
                for (int attempt = 0; attempt < 15; attempt++) {
                    result = body(client.send(request(task + "/result", "Alice").GET().build(),
                            HttpResponse.BodyHandlers.ofString()));
                    if ("SUCCEEDED".equals(result.path("state").asText())) break;
                    Thread.sleep(50);
                }
                assertEquals("synthetic task result", result.path("result").path("text").asText());
                var streamed = body(client.send(request(task + "/events?afterSeq=2", "Alice").GET().build(),
                        HttpResponse.BodyHandlers.ofString())).path("events");
                assertEquals(2, streamed.size());
                assertEquals("STEP_FINISHED", streamed.path(0).path("type").asText());
                assertEquals("TASK_FINISHED", streamed.path(1).path("type").asText());
                assertEquals(1, dispatched.get());
            }
        }
    }

    private static HttpRequest.Builder request(String url, String user) {
        var builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(4));
        if (user != null) builder.header("X-User-Key", user);
        return builder;
    }

    private static JsonNode post(HttpClient client, String url, String user, String payload) throws Exception {
        return body(client.send(request(url, user).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString()));
    }

    private static JsonNode body(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body()).path("data");
    }
}
