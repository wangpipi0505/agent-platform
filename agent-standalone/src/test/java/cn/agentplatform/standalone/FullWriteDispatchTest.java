package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleVerifier.SkillIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "AGENT_FULL_WRITE_TEST_JDBC_URL",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:55496/full_write")
final class FullWriteDispatchTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DIGEST = "sha256:" + "1".repeat(64);
    private static final SkillIdentity SKILL = new SkillIdentity("apply", 2, DIGEST);
    private static final String KEY = "fixture-reviewer-key-full-only-force-0dbc48cf";
    private static final String RUN = "run-0123456789abcdef0123";
    private static final Duration LONG_LEASE = Duration.ofSeconds(12);
    @TempDir Path work;

    @BeforeAll
    static void createSchema() throws Exception {
        try (var connection = connect(); var sql = connection.createStatement()) {
            assertEquals(16, connection.getMetaData().getDatabaseMajorVersion());
            sql.execute("CREATE SCHEMA agent_runtime");
            for (String migration : new String[]{"V002__full_task_journal.sql", "V004__full_write_approval.sql"}) {
                try (var resource = FullWriteDispatchTest.class.getResourceAsStream("/db/agent-runtime/" + migration)) {
                    sql.execute(new String(resource.readAllBytes(), UTF_8));
                }
            }
        }
    }

    @Test
    void twoWorkersShareExactSignedApprovalAndSendOnlyOnce() throws Exception {
        try (var fixture = fixture(200, 12); var workers = Executors.newSingleThreadExecutor()) {
            var scope = scope("a", "valid");
            var lease = claim(fixture.first, scope, "first", LONG_LEASE);
            var grant = grant("valid-grant");
            var context = context(scope, grant);
            var request = fixture.tool.prepare(arguments("valid-grant", "first-target"));
            var rawAction = new FullTaskJournal.WriteAction(SKILL.code(), "2", null, null);
            assertEquals("23502", assertThrows(SQLException.class, () -> fixture.first.beginWrite(
                    lease, "raw-without-review", DIGEST, rawAction, () -> {})).getSQLState());

            var runtime = new RuntimeExecution("Fixture prompt", "primary", Set.of("chat", "tools"), fixture.tools,
                    Map.of(SKILL.code(), SKILL), (round, modelRequest, chunks) -> {
                var reply = JSON.createObjectNode().put("text", round == 0 ? "" : "completed");
                var calls = reply.putArray("toolCalls");
                if (round == 0) calls.addObject().put("id", "call").put("name", SKILL.code())
                        .putObject("arguments").put("target", "first-target");
                else assertTrue(modelRequest.messages().getLast().get("content").toString().contains("\"updated\":true"));
                return reply;
            }, Clock.systemUTC(), (ctx, tool, prepared, callId) -> {
                throw new AssertionError("A full write cannot enter the lite adapter");
            }, new RuntimeExecution.Signals() {});
            var full = new RuntimeExecution.Context(scope.releaseId(), scope.userKey(), "session-full", RUN, 1, grant,
                    new FullExecutionCheckpoints(fixture.first, lease, RUN, DIGEST, fixture.writerA));
            var waiting = workers.submit(() -> runtime.direct(full, java.util.List.of(Map.of("role", "user", "content", "update fixture"))));
            var pending = awaitPending(fixture.writerB, lease.task().id());
            assertEquals(0, fixture.sent.get());
            assertFalse(waiting.isDone());
            assertFalse(pending.toString().contains("first-target"));
            var frozenIntent = grant.intents().get(SKILL.code());
            var frozenAction = new FullTaskJournal.WriteAction(SKILL.code(), "2", frozenIntent.id(), frozenIntent.expiresAt());
            assertEquals("23503", assertThrows(SQLException.class, () -> fixture.first.beginConfirmedWrite(
                    lease, pending.path("stepId").asText(), ConfirmedWrites.argumentsDigest(request.arguments()),
                    frozenAction, () -> {}, connection -> pending.path("approvalId").asText())).getSQLState());
            rejected("CONFIRMATION_MISMATCH", () -> fixture.writerB.dispatchReady(lease, context, fixture.tool,
                    fixture.tool.prepare(arguments("valid-grant", "another-target")), "call", SKILL));
            rejected("CONFIRMATION_RECEIPT_INVALID", () -> fixture.writerB.applyReceipt(
                    signed(pending, "APPROVE", DIGEST, Instant.now())));
            assertEquals(0, fixture.sent.get());
            var signed = signed(pending, "APPROVE", pending.path("actionSha256").asText(), Instant.now());
            assertEquals("APPROVED", fixture.writerB.applyReceipt(signed).path("state").asText());
            assertEquals("completed", waiting.get(4, TimeUnit.SECONDS));
            assertEquals(1, fixture.sent.get());
            assertEquals("CONSUMED", fixture.writerB.applyReceipt(signed).path("state").asText());
            assertTrue(fixture.writerB.dispatchReady(lease, context, fixture.tool, request, "call", SKILL).path("updated").asBoolean());
            assertEquals(1, fixture.sent.get());
            try (var connection = connect(); var check = connection.prepareStatement("""
                    SELECT a.dispatch_key,r.approval_id,a.state FROM full_write_attempt a
                    JOIN full_write_approval r ON r.approval_id=a.approval_id WHERE a.task_id=?
                    """)) {
                check.setString(1, lease.task().id());
                try (var row = check.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals(fixture.key.get(), row.getString(1));
                    assertEquals(pending.path("approvalId").asText(), row.getString(2));
                    assertEquals("APPLIED", row.getString(3));
                    assertFalse(row.next());
                }
            }
        }
    }

    @Test
    void deniedApprovedButExpiredAndSupersededReviewCannotDispatch() throws Exception {
        try (var fixture = fixture(200, 2)) {
            var denied = scope("b", "denied");
            var deniedLease = claim(fixture.first, denied, "first", Duration.ofMillis(850));
            var deniedContext = context(denied, grant("deny-intent"));
            var denyRequest = fixture.tool.prepare(arguments("deny-intent", "one"));
            rejected("CONFIRMATION_PENDING", () ->
                    fixture.writerA.dispatchReady(deniedLease, deniedContext, fixture.tool, denyRequest, "call", SKILL));
            var refusal = awaitPending(fixture.writerB, deniedLease.task().id());
            fixture.writerB.applyReceipt(signed(refusal, "DENY", refusal.path("actionSha256").asText(), Instant.now()));
            rejected("CONFIRMATION_DENIED", () ->
                    fixture.writerA.dispatchReady(deniedLease, deniedContext, fixture.tool, denyRequest, "call", SKILL));
            await(deniedLease.leaseUntil());
            var deniedRestart = fixture.second.claim(denied.releaseId(), "replacement", LONG_LEASE).orElseThrow();
            rejected("CONFIRMATION_DENIED", () ->
                    fixture.writerB.dispatchReady(deniedRestart, deniedContext, fixture.tool, denyRequest, "call", SKILL));

            var expired = scope("c", "expired");
            var expiredLease = claim(fixture.first, expired, "first", LONG_LEASE);
            var expiredContext = context(expired, grant("expire-intent"));
            var expireRequest = fixture.tool.prepare(arguments("expire-intent", "two"));
            rejected("CONFIRMATION_PENDING", () ->
                    fixture.writerA.dispatchReady(expiredLease, expiredContext, fixture.tool, expireRequest, "call", SKILL));
            var timed = awaitPending(fixture.writerB, expiredLease.task().id());
            fixture.writerB.applyReceipt(signed(timed, "APPROVE", timed.path("actionSha256").asText(), Instant.now()));
            await(Instant.parse(timed.path("confirmationExpiresAt").asText()));
            rejected("CONFIRMATION_EXPIRED", () ->
                    fixture.writerA.dispatchReady(expiredLease, expiredContext, fixture.tool, expireRequest, "call", SKILL));

            var restart = scope("e", "restart");
            var original = claim(fixture.first, restart, "first", Duration.ofMillis(800));
            var firstGrant = grant("restart-intent");
            var firstContext = context(restart, firstGrant);
            var restartRequest = fixture.tool.prepare(arguments("restart-intent", "three"));
            rejected("CONFIRMATION_PENDING", () ->
                    fixture.writerA.dispatchReady(original, firstContext, fixture.tool, restartRequest, "call", SKILL));
            var originalReview = awaitPending(fixture.writerB, original.task().id());
            var originalReceipt = signed(originalReview, "APPROVE", originalReview.path("actionSha256").asText(), Instant.now());
            fixture.writerB.applyReceipt(originalReceipt);
            await(original.leaseUntil());
            var replacement = fixture.second.claim(restart.releaseId(), "replacement", LONG_LEASE).orElseThrow();
            rejected("CONFIRMATION_LEASE_CHANGED", () -> fixture.writerB.applyReceipt(originalReceipt));
            rejected("FULL_TASK_LEASE_LOST", () ->
                    fixture.writerA.dispatchReady(original, firstContext, fixture.tool, restartRequest, "call", SKILL));
            var newGrant = new ScopedToolGrant(firstGrant.tools(), firstGrant.intents(), Instant.now().plusSeconds(200));
            var newContext = context(restart, newGrant);
            rejected("CONFIRMATION_PENDING", () ->
                    fixture.writerB.dispatchReady(replacement, newContext, fixture.tool, restartRequest, "call", SKILL));
            var replacementReview = awaitPending(fixture.writerA, replacement.task().id());
            assertEquals(replacement.generation(), replacementReview.path("generation").asLong());
            assertNotEquals(originalReview.path("approvalId"), replacementReview.path("approvalId"));
            fixture.writerA.applyReceipt(signed(replacementReview, "APPROVE",
                    replacementReview.path("actionSha256").asText(), Instant.now()));
            var expiredHost = context(restart, new ScopedToolGrant(newGrant.tools(), newGrant.intents(), Instant.EPOCH));
            rejected("TOOL_GRANT_EXPIRED", () ->
                    fixture.writerB.dispatchReady(replacement, expiredHost, fixture.tool, restartRequest, "call", SKILL));
            assertEquals(0, fixture.sent.get());
        }
    }

    @Test
    void aConfirmedWriteWithAmbiguousTransportBlocksTheSameIntentInAnotherRelease() throws Exception {
        try (var fixture = fixture(503, 12)) {
            var first = scope("f", "unknown");
            var lease = claim(fixture.first, first, "first", LONG_LEASE);
            var grant = grant("unknown-intent");
            var context = context(first, grant);
            var request = fixture.tool.prepare(arguments("unknown-intent", "target"));
            rejected("CONFIRMATION_PENDING", () ->
                    fixture.writerA.dispatchReady(lease, context, fixture.tool, request, "call", SKILL));
            var review = awaitPending(fixture.writerB, lease.task().id());
            fixture.writerB.applyReceipt(signed(review, "APPROVE", review.path("actionSha256").asText(), Instant.now()));
            rejected("WRITE_OUTCOME_UNKNOWN", () ->
                    fixture.writerA.dispatchReady(lease, context, fixture.tool, request, "call", SKILL));
            assertEquals(1, fixture.sent.get());
            assertEquals(FullTaskJournal.State.AWAITING_RECONCILIATION, fixture.second.find(first).orElseThrow().state());

            var second = scope("8", "another");
            var later = claim(fixture.second, second, "second", LONG_LEASE);
            rejected("WRITE_OUTCOME_UNKNOWN", () -> fixture.writerB.dispatchReady(later, context(second, grant),
                    fixture.tool, request, "call", SKILL));
            assertEquals(1, fixture.sent.get());
            assertEquals(1, fixture.writerB.summary().unknown());

            var unknown = fixture.writerB.pending().stream()
                    .filter(view -> lease.task().id().equals(view.path("taskId").textValue()))
                    .filter(view -> "reconciliation".equals(view.path("kind").textValue())).findFirst().orElseThrow();
            assertEquals(fixture.key.get(), unknown.path("dispatchKey").asText());
            var observed = JSON.createObjectNode().put("updated", true);
            String evidence = FullWriteDispatch.resultEvidenceDigest(observed);
            var reconciled = signed(unknown, "reconciliation", "APPLIED", unknown.path("actionSha256").asText(), Instant.now(), evidence);
            rejected("CONFIRMATION_RECEIPT_INVALID", () -> fixture.writerB.applyReceipt(reconciled));
            rejected("CONFIRMATION_RECEIPT_INVALID", () -> fixture.writerB.applyReceipt(reconciled,
                    JSON.createObjectNode().put("updated", false)));
            assertEquals("APPLIED", fixture.writerB.applyReceipt(reconciled, observed).path("state").asText());
            assertEquals("APPLIED", fixture.writerB.applyReceipt(reconciled, observed).path("state").asText());
            assertEquals(0, fixture.writerB.summary().unknown());
            assertEquals(observed, fixture.writerB.dispatchReady(later, context(second, grant), fixture.tool, request, "call", SKILL));
            assertEquals(1, fixture.sent.get());
        }
    }

    private Fixture fixture(int status, int seconds) throws Exception {
        Files.writeString(work.resolve("reviewer.key"), KEY);
        var settings = JSON.createObjectNode().put("validitySeconds", seconds);
        settings.putObject("reviewers").put("operator", "file:reviewer.key");
        var first = new FullTaskJournal(FullWriteDispatchTest::connect);
        var second = new FullTaskJournal(FullWriteDispatchTest::connect);
        var a = new FullWriteDispatch(first, WriteApproval.read(settings, work, null, Clock.systemUTC()),
                "tenant", "app", Clock.systemUTC(), () -> () -> {});
        var b = new FullWriteDispatch(second, WriteApproval.read(settings, work, null, Clock.systemUTC()),
                "tenant", "app", Clock.systemUTC(), () -> () -> {});
        var network = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var sent = new AtomicInteger();
        var idempotencyKey = new AtomicReference<String>();
        network.createContext("/apply", exchange -> {
            try (exchange) {
                sent.incrementAndGet();
                idempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                exchange.getRequestBody().readAllBytes();
                byte[] body = "{\"updated\":true}".getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var contract = JSON.readTree("""
                {"type":"HTTP","invocationKind":"SYNC","endpointRef":"tools.apply","httpMethod":"POST",
                 "authScheme":"NONE","path":"/apply","timeoutMs":2500,
                 "execution":{"readonly":false,"sideEffect":true,"approval":{"businessIntentInput":"intent"}},
                 "inputSchema":{"type":"object","properties":{"intent":{"type":"string"},"target":{"type":"string"}},
                    "required":["intent","target"]},
                 "outputSchema":{"type":"object","properties":{"updated":{"type":"boolean"}},"required":["updated"]}}
                """);
        var deployed = JSON.createObjectNode();
        deployed.putObject("apply").put("origin", "http://127.0.0.1:" + network.getAddress().getPort());
        var tools = LocalTools.read(Map.of("apply", contract), deployed, work);
        network.start();
        return new Fixture(first, second, a, b, tools, tools.require("apply"), network, sent, idempotencyKey);
    }

    private static FullTaskJournal.Lease claim(FullTaskJournal journal, FullTaskJournal.TaskScope scope, String worker,
                                               Duration duration) throws SQLException {
        journal.submit(scope, new FullTaskJournal.TaskInput("AGENT", "Update the local fixture", JSON.createObjectNode()));
        return journal.claim(scope.releaseId(), worker, duration).orElseThrow();
    }

    private static ScopedToolGrant grant(String intent) {
        var now = Instant.now();
        return new ScopedToolGrant(Set.of(SKILL.code()), Map.of(SKILL.code(), new ScopedToolGrant.Intent(intent, now.plusSeconds(300))),
                now.plusSeconds(180));
    }

    private static RuntimeExecution.Context context(FullTaskJournal.TaskScope scope, ScopedToolGrant grant) {
        return new RuntimeExecution.Context(scope.releaseId(), scope.userKey(), "session-full", RUN, 1, grant);
    }

    private Path signed(ObjectNode view, String decision, String action, Instant time) throws Exception {
        return signed(view, "confirmation", decision, action, time, null);
    }

    private Path signed(JsonNode view, String kind, String decision, String action, Instant time, String evidence) throws Exception {
        String id = view.path("approvalId").asText();
        String message = String.join("\n", "agent-platform.write-confirmation.v1", kind, id, action,
                "operator", time.toString(), decision, evidence == null ? "" : evidence) + "\n";
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY.getBytes(UTF_8), "HmacSHA256"));
        var receipt = JSON.createObjectNode().put("kind", kind).put("approvalId", id).put("actionSha256", action)
                .put("reviewer", "operator").put("decidedAt", time.toString()).put("decision", decision)
                .put("mac", HexFormat.of().formatHex(mac.doFinal(message.getBytes(UTF_8))));
        if (evidence != null) receipt.put("evidenceSha256", evidence);
        return Files.writeString(Files.createTempFile(work, "review-", ".json"), receipt.toString());
    }

    private static ObjectNode awaitPending(FullWriteDispatch writer, String taskId) throws Exception {
        for (int count = 0; count < 80; count++) {
            for (var review : writer.pending()) {
                if (taskId.equals(review.path("taskId").asText())) return review;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("The write never published a review");
    }

    private static void await(Instant time) throws SQLException {
        try (var connection = connect(); var wait = connection.prepareStatement(
                "SELECT pg_sleep(GREATEST(0, extract(epoch FROM (?::timestamptz - clock_timestamp()))) + 0.02)")) {
            wait.setObject(1, OffsetDateTime.ofInstant(time, ZoneOffset.UTC));
            wait.executeQuery().close();
        }
    }

    private static Connection connect() throws SQLException {
        var connection = DriverManager.getConnection(System.getenv("AGENT_FULL_WRITE_TEST_JDBC_URL"), "postgres", "");
        try (var session = connection.createStatement()) {
            session.execute("SET search_path TO agent_runtime");
        }
        return connection;
    }

    private static FullTaskJournal.TaskScope scope(String digit, String request) {
        return new FullTaskJournal.TaskScope("sha256:" + digit.repeat(64), "operator-user", request);
    }

    private static ObjectNode arguments(String intent, String target) {
        return JSON.createObjectNode().put("intent", intent).put("target", target);
    }

    private static void rejected(String code, org.junit.jupiter.api.function.Executable work) {
        assertEquals(code, assertThrows(InstallRejected.class, work).code());
    }

    private record Fixture(FullTaskJournal first, FullTaskJournal second, FullWriteDispatch writerA, FullWriteDispatch writerB,
                           LocalTools tools, LocalTools.Tool tool, HttpServer network, AtomicInteger sent, AtomicReference<String> key)
            implements AutoCloseable {
        @Override public void close() {
            network.stop(0);
        }
    }
}
