package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "AGENT_FULL_SESSION_PG_PASSWORD", matches = ".+")
class FullSessionStatePostgresTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RELEASE = "sha256:" + "a".repeat(64);
    private static final String CONTENT = "sha256:" + "b".repeat(64);
    private static final String HOST_KEY = "local-http-postgres-test-key";
    @TempDir Path configDirectory;

    @Test
    @Timeout(60)
    void twoInstancesShareOwnedSessionsPlansAndResumableEventCursors() throws Exception {
        var settings = JSON.readTree("""
                {"host":"127.0.0.1","port":55493,"database":"full_session","user":"full_test",
                 "secretRef":"env:AGENT_FULL_SESSION_PG_PASSWORD","sslMode":"disable"}
                """);
        var candidate = new RuntimeInstaller.Installation("full-local", "proof", RELEASE, CONTENT,
                "sha256:" + "c".repeat(64), "full", 1, true);
        var firstConnection = FullPostgres.read(settings, configDirectory);
        firstConnection.prepare(candidate);
        var secondConnection = FullPostgres.read(settings, configDirectory);
        secondConnection.check(candidate);
        var app = new BundleVerifier.AppInfo("proof", "Proof", 1, "CHAT", "Frozen", 24, 12);
        var a = new SessionState(firstConnection, candidate, app, Clock.systemUTC());
        var b = new SessionState(secondConnection, candidate, app, Clock.systemUTC());
        String session = a.create("owner");

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = threads.submit(() -> a.submit(session, "owner", "request", "input", "model", CONTENT));
            var two = threads.submit(() -> b.submit(session, "owner", "request", "input", "model", CONTENT));
            var first = one.get(5, TimeUnit.SECONDS);
            var second = two.get(5, TimeUnit.SECONDS);
            assertEquals(first.runId(), second.runId());
            assertEquals(1, List.of(first, second).stream().filter(SessionState.Turn::fresh).count());

            var plan = a.propose(session, "owner", first, JSON.createObjectNode().put("text", "proof"));
            assertEquals(404, assertThrows(RequestRejected.class, () -> b.plan(first.runId(), "other")).status());
            b.decidePlan(first.runId(), "owner", plan.digest(), true, false);
            assertEquals("APPROVED", a.plan(first.runId(), "owner").state());

            var pending = new ArrayList<java.util.concurrent.Future<?>>();
            for (int index = 0; index < 16; index++) {
                var state = index % 2 == 0 ? a : b;
                pending.add(threads.submit(() -> {
                    state.executionEvent(session, "owner", first, "proof/record", Map.of());
                    return null;
                }));
            }
            for (var completion : pending) completion.get(5, TimeUnit.SECONDS);
            b.finish(session, "owner", first, "done", null);
            var fromCursor = a.events(session, "owner", 4, 64);
            assertEquals(LongStream.rangeClosed(5, 22).boxed().toList(), fromCursor.stream().map(SessionState.Event::seq).toList());
            assertEquals("turn/end", fromCursor.getLast().type());
            assertEquals(22, b.get(session, "owner").eventWatermark());
            assertEquals(404, assertThrows(RequestRejected.class, () -> b.events(session, "other", 4, 64)).status());
            var run = (JsonNode) b.run(first.runId(), "owner").get("run");
            assertEquals(RELEASE, run.path("releaseId").textValue());
            var assets = new LocalSessionAssets(secondConnection, candidate, Clock.systemUTC());
            assertEquals("done", assets.retrieve("owner", session, null, "DONE", 5).path("items").path(0).path("text").textValue());
            assertEquals(404, assertThrows(RequestRejected.class, () -> assets.retrieve("other", session, null, "done", 5)).status());
            var artifact = assets.artifacts("owner", first.runId()).getFirst();
            var bytes = assets.download("owner", first.runId(), artifact.artifactId()).content();
            assertEquals(artifact.digest(), ConfirmedWrites.digest(bytes).substring(7));
            assertEquals("done", JSON.readTree(bytes).path("text").textValue());
            assertEquals(404, assertThrows(RequestRejected.class, () ->
                    assets.download("other", first.runId(), artifact.artifactId())).status());

            var journal = new FullTaskJournal(firstConnection::open);
            var job = a.submitTask("owner", "shared-task", "read count", "input", "model", CONTENT, "AGENT");
            var repeated = b.submitTask("owner", "shared-task", "read count", "input", "model", CONTENT, "AGENT");
            assertEquals(job.id(), repeated.id());
            assertEquals(job.id(), journal.find(RELEASE, "owner", job.id()).orElseThrow().id());
            assertEquals(job.turn().runId(), journal.find(RELEASE, "owner", job.id()).orElseThrow()
                    .input().inputs().path("runId").textValue());
            assertTrue(journal.find(RELEASE, "other", job.id()).isEmpty());
            assertAdmissionRollback(firstConnection, journal, a);
            var scope = new FullTaskJournal.TaskScope(RELEASE, "owner", "shared-task");
            assertTrue(journal.claim(new FullTaskJournal.TaskScope(RELEASE, "other", "shared-task"),
                    "other-worker", Duration.ofSeconds(15)).isEmpty());
            var lease = journal.claim(scope, "local-worker", Duration.ofSeconds(15)).orElseThrow();
            assertTerminalRollback(firstConnection, journal, b, lease);
            a.finishFullTask(lease, "verified task output", null);
            assertEquals(FullTaskJournal.State.SUCCEEDED, journal.find(scope).orElseThrow().state());
            assertEquals("SUCCEEDED", b.task(job.id(), "owner").turn().status());
            assertEquals("FULL_TASK_LEASE_LOST", assertThrows(InstallRejected.class,
                    () -> a.finishFullTask(lease, "second result", null)).code());
        }
        assertHttpTakeover(firstConnection, secondConnection, candidate, a, b);
    }

    private void assertHttpTakeover(FullPostgres first, FullPostgres second, RuntimeInstaller.Installation candidate,
            SessionState a, SessionState b) throws Exception {
        Files.writeString(configDirectory.resolve("host.key"), HOST_KEY);
        var modelCalls = new AtomicInteger();
        String path = "/v1/apps/proof/tasks";
        String taskBody = "{\"goal\":\"full HTTP\",\"mode\":\"AGENT\",\"requestId\":\"http-full-task\"}";
        try (var client = HttpClient.newHttpClient()) {
            String task;
            String run;
            try (var primary = listen(first, candidate, a, modelCalls)) {
                var accepted = request(client, primary.port(), path, "owner", taskBody, 200);
                task = accepted.path("taskId").textValue();
                run = accepted.path("runId").textValue();
                awaitState(client, primary.port(), "/v1/runs/" + run + "/plan", "state", "PENDING");
            }
            try (var successor = listen(second, candidate, b, modelCalls)) {
                int port = successor.port();
                assertEquals(task, request(client, port, path, "owner", taskBody, 200).path("taskId").textValue());
                var plan = awaitState(client, port, "/v1/runs/" + run + "/plan", "state", "PENDING");
                var approval = JSON.createObjectNode().put("planDigest", plan.path("planDigest").textValue())
                        .put("approve", true).toString();
                request(client, port, "/v1/runs/" + run + "/plan/confirm", "other", approval, 404);
                request(client, port, "/v1/runs/" + run + "/plan/confirm", "owner", approval, 200);
                awaitState(client, port, "/v1/runs/" + run, "status", "SUCCEEDED");
                assertEquals(1, modelCalls.get());
                String stream = "/v1/tasks/" + task + "/events/stream";
                request(client, port, stream, "other", null, 404);
                var resumed = client.send(http(port, stream, "owner").header("Last-Event-ID", "3").GET().build(),
                        HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, resumed.statusCode());
                var ids = new ArrayList<Long>();
                try (var reader = new BufferedReader(new InputStreamReader(resumed.body(), StandardCharsets.UTF_8))) {
                    for (String line; (line = reader.readLine()) != null;) {
                        if (line.startsWith("id: ")) ids.add(Long.parseLong(line.substring(4)));
                        if (line.equals("event: TASK_FINISHED")) break;
                    }
                }
                assertEquals(List.of(4L, 5L, 6L), ids);
            }
        }
    }

    private RuntimeHttp listen(FullPostgres postgres, RuntimeInstaller.Installation candidate, SessionState sessions,
            AtomicInteger modelCalls) throws Exception {
        var guard = HostAccess.read(JSON.readTree("{\"sharedKeyRef\":\"file:host.key\"}"), configDirectory);
        var tools = LocalTools.read(Map.of(), JSON.createObjectNode(), configDirectory);
        var execution = new RuntimeExecution("Frozen", "primary", Set.of("chat"), tools, Map.of(),
                (round, request, output) -> {
                    modelCalls.incrementAndGet();
                    var response = JSON.createObjectNode().put("text", "full task finished");
                    response.putArray("toolCalls");
                    return response;
                }, Clock.systemUTC(), (context, tool, prepared, id) -> {
                    throw new AssertionError("The fixture has no write capability");
                }, new RuntimeExecution.Signals() {});
        var server = new RuntimeHttp(HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0), guard, sessions,
                "proof", "model", CONTENT, "confirm", execution, Clock.systemUTC(), null,
                new LocalSessionAssets(postgres, candidate, Clock.systemUTC()), run -> {}, new FullTaskJournal(postgres::open));
        server.start();
        return server;
    }

    private static JsonNode awaitState(HttpClient client, int port, String path, String field, String state)
            throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            var response = client.send(http(port, path, "owner").GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                var data = JSON.readTree(response.body()).path("data");
                if (state.equals(data.path(field).textValue())) return data;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Did not reach " + state + " at " + path);
    }

    private static JsonNode request(HttpClient client, int port, String path, String user, String body, int status)
            throws Exception {
        var builder = http(port, path, user);
        if (body != null) builder.POST(HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body()).path("data");
    }

    private static HttpRequest.Builder http(int port, String path, String user) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(6))
                .header("X-User-Key", user).header("X-Agent-Access-Key", HOST_KEY);
    }

    private static void assertTerminalRollback(FullPostgres postgres, FullTaskJournal journal, SessionState sessions,
            FullTaskJournal.Lease lease) throws Exception {
        try (var connection = postgres.open(); var sql = connection.createStatement()) {
            sql.execute("""
                    CREATE FUNCTION agent_runtime.reject_test_terminal() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                      IF NEW.type = 'turn/end' THEN RAISE EXCEPTION 'fixture terminal persistence failure'; END IF;
                      RETURN NEW;
                    END;
                    $$
                    """);
            sql.execute("""
                    CREATE TRIGGER reject_test_terminal BEFORE INSERT ON agent_runtime.runtime_event
                    FOR EACH ROW EXECUTE FUNCTION agent_runtime.reject_test_terminal()
                    """);
            try {
                assertThrows(java.sql.SQLException.class, () -> sessions.finishFullTask(lease, "rollback", null));
                assertEquals(FullTaskJournal.State.RUNNING, journal.find(lease.task().scope()).orElseThrow().state());
                assertEquals("RUNNING", sessions.task(lease.task().id(), "owner").turn().status());
            } finally {
                sql.execute("DROP TRIGGER reject_test_terminal ON agent_runtime.runtime_event");
                sql.execute("DROP FUNCTION agent_runtime.reject_test_terminal()");
            }
        }
    }

    private static void assertAdmissionRollback(FullPostgres postgres, FullTaskJournal journal, SessionState sessions)
            throws Exception {
        try (var connection = postgres.open(); var sql = connection.createStatement()) {
            sql.execute("""
                    CREATE FUNCTION agent_runtime.reject_test_task() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                      IF NEW.request_id = 'failing-task' THEN RAISE EXCEPTION 'fixture admission failure'; END IF;
                      RETURN NEW;
                    END;
                    $$
                    """);
            sql.execute("""
                    CREATE TRIGGER reject_test_task BEFORE INSERT ON agent_runtime.runtime_task
                    FOR EACH ROW EXECUTE FUNCTION agent_runtime.reject_test_task()
                    """);
            try {
                assertThrows(java.sql.SQLException.class, () -> sessions.submitTask(
                        "owner", "failing-task", "rollback", "input", "model", CONTENT, "AGENT"));
                var scope = new FullTaskJournal.TaskScope(RELEASE, "owner", "failing-task");
                assertTrue(journal.find(scope).isEmpty());
                try (var query = sql.executeQuery("SELECT count(*) FROM runtime_turn WHERE request_id='failing-task'")) {
                    query.next();
                    assertEquals(0, query.getInt(1));
                }
            } finally {
                sql.execute("DROP TRIGGER reject_test_task ON agent_runtime.runtime_task");
                sql.execute("DROP FUNCTION agent_runtime.reject_test_task()");
            }
        }
    }
}
