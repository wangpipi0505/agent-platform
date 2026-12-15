package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class LocalSessionAssetsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RELEASE = "sha256:" + "1".repeat(64);
    private static final String CONTENT = "sha256:" + "2".repeat(64);
    private static final String MODEL = "sha256:" + "3".repeat(64);
    private static final String TENANT = "fixture-tenant";
    private static final String APP = "fixture-app";
    @TempDir Path work;
    private final FixtureClock clock = new FixtureClock();

    @Test
    void retrievesOnlyVisibleMessagesFromTheRequestedOwnedSessionAndItsAuthorizedRun() throws Exception {
        var state = state(TENANT, APP);
        var owner = state.create("Alice");
        var directTurn = state.submit(owner, "Alice", "visible", "查找 项目代号", "fixture-model", MODEL);
        state.executionEvent(owner, "Alice", directTurn, "tool/detail", Map.of("text", "项目代号 hidden tool trace"));
        state.finish(owner, "Alice", directTurn, "项目代号 visible answer", null);
        var otherSession = state.create("Alice");
        var other = state.submit(otherSession, "Alice", "other-chat", "项目代号 other session", "fixture-model", MODEL);
        state.finish(otherSession, "Alice", other, "项目代号 other answer", null);
        var task = state.submitTask("Alice", "task", "look up", "项目代号 private task input", "fixture-model", MODEL, "AGENT");
        state.finish(task.sessionId(), "Alice", task.turn(), "项目代号 private task result", null);
        var assets = assets();

        var found = assets.retrieve("Alice", owner, null, "项目代号", 10).path("items");
        assertEquals(2, found.size());
        assertEquals("assistant", found.path(0).path("role").asText());
        assertEquals("user", found.path(1).path("role").asText());
        assertTrue(found.path(0).path("text").asText().contains("visible answer"));
        assertFalse(found.toString().contains("hidden tool trace"));
        assertFalse(found.toString().contains("other session"));
        assertFalse(found.toString().contains("private task"));
        assertEquals(404, rejected(() -> assets.retrieve("alice", owner, null, "项目代号", 10)).status());
        assertEquals(404, rejected(() -> assets.retrieve("Alice", owner, other.runId(), "项目代号", 10)).status());
        assertEquals(404, rejected(() -> assets.retrieve("Alice", task.sessionId(), null, "项目代号", 10)).status());
        assertEquals(2, assets.retrieve("Alice", task.sessionId(), task.turn().runId(), "项目代号", 10).path("items").size());
        assertEquals(404, rejected(() -> assets.retrieve("Alice", separateTenantSession(), null, "项目代号", 10)).status());
        String foreignApp = state(TENANT, "other-app").create("Alice");
        assertEquals(404, rejected(() -> assets.retrieve("Alice", foreignApp, null, "项目代号", 10)).status());
        assertEquals(400, rejected(() -> assets.retrieve("Alice", owner, null, "", 21)).status());
    }

    @Test
    void downloadsOnlyTheCommittedOwnedArtifactAndPinsItsExactBytesAndPublishedDigest() throws Exception {
        var state = state(TENANT, APP);
        var owner = state.create("Alice");
        var first = state.submit(owner, "Alice", "first", "first question", "fixture-model", MODEL);
        state.finish(owner, "Alice", first, "first answer 项目", null);
        var second = state.submit(owner, "Alice", "second", "second question", "fixture-model", MODEL);
        state.finish(owner, "Alice", second, "second answer", null);
        var pending = state.submit(owner, "Alice", "pending", "pending question", "fixture-model", MODEL);
        var assets = assets();

        var receipt = assets.artifacts("Alice", first.runId()).getFirst();
        assertEquals("task_result_" + first.runId().substring(2), receipt.artifactId());
        assertEquals(first.runId(), receipt.runId());
        assertEquals("application/json", receipt.mediaType());
        assertEquals(CONTENT.substring(7), receipt.publishedDigest());
        assertEquals("/v1/runs/" + first.runId() + "/artifacts/" + receipt.artifactId() + "/download", receipt.downloadPath());
        var attachment = assets.download("Alice", first.runId(), receipt.artifactId());
        byte[] bytes = attachment.content();
        assertEquals("first answer 项目", JSON.readTree(bytes).path("text").asText());
        assertEquals(bytes.length, receipt.bytes());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), receipt.digest());
        assertFalse(new String(bytes, UTF_8).contains("second answer"));
        bytes[0] = '!';
        assertTrue(new String(attachment.content(), UTF_8).startsWith("{"));
        assertEquals(404, rejected(() -> assets.download("alice", first.runId(), receipt.artifactId())).status());
        assertEquals(404, rejected(() -> assets.artifacts("alice", first.runId())).status());
        assertEquals(404, rejected(() -> assets.download("Alice", second.runId(), receipt.artifactId())).status());
        assertEquals(404, rejected(() -> assets.download("Alice", first.runId(), "../runtime.yaml")).status());
        var outsideApplication = new LocalSessionAssets(database(), TENANT, "other-app", clock);
        assertEquals(404, rejected(() -> outsideApplication.download("Alice", first.runId(), receipt.artifactId())).status());
        assertTrue(assets.artifacts("Alice", pending.runId()).isEmpty());
        state.finish(owner, "Alice", pending, "", "UPSTREAM_FAILED");
        assertTrue(assets.artifacts("Alice", pending.runId()).isEmpty());
    }

    @Test
    void refusesExpiredOrDeletedScopesAndDoesNotMintOversizedOrUnpinnedOutputs() throws Exception {
        var state = state(TENANT, APP);
        var owner = state.create("Alice");
        var initial = state.submit(owner, "Alice", "expired", "retain marker", "fixture-model", MODEL);
        state.finish(owner, "Alice", initial, "retain answer", null);
        var assets = assets();
        String id = assets.artifacts("Alice", initial.runId()).getFirst().artifactId();
        clock.advance(Duration.ofHours(25));
        assertEquals(404, rejected(() -> assets.retrieve("Alice", owner, null, "retain", 10)).status());
        assertEquals(404, rejected(() -> assets.download("Alice", initial.runId(), id)).status());

        String current = state.create("Alice");
        var huge = state.submit(current, "Alice", "huge", "huge question", "fixture-model", MODEL);
        state.finish(current, "Alice", huge, "x".repeat(1_100_000), null);
        assertTrue(assets.artifacts("Alice", huge.runId()).isEmpty());
        var small = state.submit(current, "Alice", "small", "small question", "fixture-model", MODEL);
        state.finish(current, "Alice", small, "small answer", null);
        var receipt = assets.artifacts("Alice", small.runId()).getFirst();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database());
             var controls = connection.createStatement();
             var delete = connection.prepareStatement("DELETE FROM runtime_session WHERE session_id=?")) {
            controls.execute("PRAGMA foreign_keys=ON");
            delete.setString(1, current);
            assertEquals(1, delete.executeUpdate());
        }
        assertEquals(404, rejected(() -> assets.download("Alice", small.runId(), receipt.artifactId())).status());
        assertEquals(404, rejected(() -> assets.retrieve("Alice", current, null, "small", 10)).status());

        var prior = new SessionState(database(), TENANT, app(APP), RELEASE, clock);
        String oldSession = prior.create("Alice");
        var historical = prior.submit(oldSession, "Alice", "legacy", "legacy question", "fixture-model", MODEL);
        prior.finish(oldSession, "Alice", historical, "legacy answer", null);
        assertTrue(assets.artifacts("Alice", historical.runId()).isEmpty());
        assertEquals(2, assets.retrieve("Alice", oldSession, null, "legacy", 10).path("items").size());
    }

    @Test
    @Timeout(12)
    void hostHttpChecksOwnerForMemoryResultReceiptAndAttachment() throws Exception {
        var state = state(TENANT, APP);
        var session = state.create("Alice");
        var message = state.submit(session, "Alice", "chat", "probe request", "fixture-model", MODEL);
        state.finish(session, "Alice", message, "probe answer", null);
        var task = state.submitTask("Alice", "task", "fixture goal", "fixture input", "fixture-model", MODEL, "AGENT");
        state.finish(task.sessionId(), "Alice", task.turn(), "fixture result", null);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var guard = HostAccess.read(JSON.createObjectNode(), work);
        try (var runtime = new RuntimeHttp(server, guard, state, APP, "fixture-model", MODEL,
                "off", null, clock, null, assets(), run -> {});
             var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            runtime.start();
            String base = "http://127.0.0.1:" + runtime.port();
            String memory = base + "/v1/apps/" + APP + "/sessions/" + session + "/memory/search?query=probe";
            var search = http(client, memory, "Alice");
            assertEquals(200, search.statusCode());
            assertEquals(2, JSON.readTree(search.body()).path("data").path("items").size());
            assertEquals(404, http(client, memory, "alice").statusCode());
            assertEquals(400, http(client, memory, null).statusCode());

            String resultLink = base + "/v1/tasks/" + task.id() + "/result";
            var result = http(client, resultLink, "Alice");
            assertEquals(200, result.statusCode());
            var receipt = JSON.readTree(result.body()).path("data").path("artifacts").path(0);
            String download = base + receipt.path("downloadPath").asText();
            assertEquals(404, http(client, resultLink, "alice").statusCode());
            assertEquals(404, http(client, download, "alice").statusCode());
            var attachment = http(client, download, "Alice");
            assertEquals(200, attachment.statusCode());
            assertEquals("fixture result", JSON.readTree(attachment.body()).path("text").asText());
            assertEquals(receipt.path("bytes").asInt(-1), attachment.body().length);
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(attachment.body()));
            assertEquals(sha, receipt.path("digest").asText());
            assertEquals("\"" + sha + "\"", attachment.headers().firstValue("ETag").orElseThrow());
            assertTrue(attachment.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment;"));
        }
    }

    private static HttpResponse<byte[]> http(HttpClient client, String url, String user) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3));
        if (user != null) request.header("X-User-Key", user);
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static RequestRejected rejected(org.junit.jupiter.api.function.Executable attempt) {
        return assertThrows(RequestRejected.class, attempt);
    }

    private String separateTenantSession() throws Exception {
        var state = state("another-tenant", APP);
        return state.create("Alice");
    }

    private SessionState state(String tenant, String code) throws Exception {
        return new SessionState(database(), tenant, app(code), RELEASE, CONTENT, clock);
    }

    private static BundleVerifier.AppInfo app(String code) {
        return new BundleVerifier.AppInfo(code, "fixture", 1, "CHAT", "fixture prompt", 24, 20);
    }

    private Path database() {
        return work.resolve("runtime.sqlite");
    }

    private LocalSessionAssets assets() {
        return new LocalSessionAssets(database(), TENANT, APP, clock);
    }

    private static final class FixtureClock extends Clock {
        private Instant time = Instant.parse("2026-12-15T04:30:00Z");

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(time, zone); }
        @Override public Instant instant() { return time; }

        void advance(Duration duration) { time = time.plus(duration); }
    }
}
