package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.agentplatform.bundle.BundleVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
    @TempDir Path configDirectory;

    @Test
    @Timeout(40)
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
        }
    }
}
