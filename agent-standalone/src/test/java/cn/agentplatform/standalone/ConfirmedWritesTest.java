package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(15)
class ConfirmedWritesTest {
    private static final String RELEASE = "sha256:" + "3".repeat(64);
    private static final String EVIDENCE = "sha256:" + "2".repeat(64);
    private static final String REVIEWER = "fixture-operator";
    private static final String KEY = "local-fixture-review-key-made-only-for-this-test";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode ARGUMENTS = JSON.createObjectNode().put("status", "ready").put("caseId", 7);
    private static final ConfirmedWrites.Admission ADMIT = () -> () -> {};
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-15T04:00:00Z"));
    private final AtomicInteger writes = new AtomicInteger();
    private final List<String> dispatchKeys = java.util.Collections.synchronizedList(new ArrayList<>());
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final FixtureClock clock = new FixtureClock();
    @TempDir Path work;
    private HttpServer tool;
    private WriteLedger ledger;
    private WriteApproval approval;
    private ConfirmedWrites runtime;

    @BeforeEach
    void startLoopbackFixture() throws Exception {
        var reviewers = JSON.createObjectNode();
        reviewers.putObject("reviewers").put(REVIEWER, "file:fixture.key");
        Files.writeString(work.resolve("fixture.key"), KEY);
        approval = WriteApproval.read(reviewers, work, work.resolve("spool"), clock);
        ledger = WriteLedger.initialize(work, "test-tenant", "proof-app", clock);
        runtime = new ConfirmedWrites(ledger, clock, approval);
        tool = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 2);
        tool.createContext("/fixture-write", exchange -> {
            try (exchange) {
                var digest = exchange.getRequestHeaders().getFirst("Idempotency-Key");
                if (!"POST".equals(exchange.getRequestMethod()) || digest == null) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                try (var input = exchange.getRequestBody()) {
                    if (!JSON.readTree(input).equals(ARGUMENTS)) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                }
                writes.incrementAndGet();
                dispatchKeys.add(digest);
                byte[] response = "{\"applied\":true}".getBytes(UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        tool.start();
    }

    @AfterEach
    void stopLoopbackFixture() {
        if (tool != null) tool.stop(0);
    }

    @Test
    void validSignedSpoolReceiptAllowsOneOutboundWriteAndDuplicatesReturnPersistedStatus() throws Exception {
        var expiry = clock.instant().plusSeconds(600);
        var initial = action("first", "business", expiry, "alice", ARGUMENTS);
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = worker.submit(() -> execute(initial));
            var pending = pending();
            assertEquals(0, writes.get());
            assertEquals("alice", pending.path("userKey").asText());
            assertFalse(pending.toString().contains("\"caseId\""));
            assertEquals("CONFIRMATION_PENDING", denied(() -> execute(action("repeat", "business", expiry, "alice", ARGUMENTS))));
            writeReceipt(pending, "confirmation", "APPROVE", null, KEY);
            assertTrue(first.get(3, TimeUnit.SECONDS).path("applied").asBoolean());
            approval.applyReceipt(ledger, approved(pending));
            assertEquals("APPLIED", execute(initial).path("status").asText());
            assertEquals("APPLIED", execute(action("later", "business", expiry, "alice", ARGUMENTS)).path("status").asText());
            assertEquals("INTENT_BINDING_CONFLICT",
                    denied(() -> execute(action("other-user", "business", expiry, "bob", ARGUMENTS))));
            assertEquals(1, writes.get());
            assertTrue(dispatchKeys.getFirst().matches("dispatch_[a-f0-9]{32}"));
        }
    }

    @Test
    void rejectsForgedDeniedExpiredAndChangedConfirmationsWithoutSendingRequests() throws Exception {
        var expiry = clock.instant().plusSeconds(20);
        var changed = action("changed", "changed-parameters", expiry, "alice", ARGUMENTS);
        var approvedLocally = ledger.request(changed);
        ledger.decide(approvedLocally.id(), changed.argumentsDigest(), REVIEWER, true);
        assertEquals(WriteLedger.State.APPROVED, ledger.request(changed).state());
        assertEquals("CONFIRMATION_MISMATCH", denied(() -> runtime.execute(changed,
                JSON.createObjectNode().put("caseId", 8), () -> {}, ADMIT, this::send)));

        var original = action("denied", "refused", expiry, "alice", ARGUMENTS);
        assertEquals("CONFIRMATION_TTY_REQUIRED", denied(() -> approval.interactiveConfirm(ledger, "fake", null)));
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var denied = worker.submit(() -> execute(original));
            var pending = pending();
            writeReceipt(pending, "confirmation", "APPROVE", null, "bad-fixture-key-is-not-an-authorized-key");
            assertEquals("CONFIRMATION_RECEIPT_INVALID", failure(denied));
            assertEquals(WriteLedger.State.PENDING, ledger.request(original).state());
            writeReceipt(pending, "confirmation", "DENY", null, KEY);
            var reviewing = worker.submit(() -> execute(original));
            assertEquals("CONFIRMATION_DENIED", failure(reviewing));
            assertEquals(WriteLedger.State.DENIED, ledger.request(original).state());

            var ending = action("expires", "expires", expiry, "alice", ARGUMENTS);
            var expired = worker.submit(() -> execute(ending));
            awaitPending("expires");
            now.set(expiry);
            assertEquals("CONFIRMATION_EXPIRED", failure(expired));
            assertEquals(0, writes.get());
        }
    }

    @Test
    void unresolvedWriteWithoutAnIntentPausesTheWholeToolAcrossUsers() throws Exception {
        var initial = action("without-intent", null, null, "alice", ARGUMENTS);
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var dispatch = worker.submit(() -> runtime.execute(initial, ARGUMENTS, () -> {}, ADMIT, (key, args) -> {
                send(key, args);
                throw new UnsupportedOperationException("Fixture simulates an unverified output schema");
            }));
            var pending = awaitPending("without-intent");
            writeReceipt(pending, "confirmation", "APPROVE", null, KEY);
            assertEquals("WRITE_OUTCOME_UNKNOWN", failure(dispatch));
            assertEquals("TOOL_RECONCILIATION_REQUIRED",
                    denied(() -> execute(action("another-user", null, null, "bob", ARGUMENTS))));
            assertEquals("TOOL_RECONCILIATION_REQUIRED", denied(() -> execute(
                    action("keyed-user", "another-intent", clock.instant().plusSeconds(60), "bob", ARGUMENTS))));
            assertEquals(1, writes.get());
        }
    }

    @Test
    void rechecksAuthorizationOutsideTheAdmissionLockBeforeSendingAnything() throws Exception {
        var expiry = clock.instant().plusSeconds(120);
        var initial = action("grant-expiring", "grant", expiry, "alice", ARGUMENTS);
        var checks = new AtomicInteger();
        var held = new java.util.concurrent.atomic.AtomicBoolean();
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var blocked = worker.submit(() -> runtime.execute(initial, ARGUMENTS, () -> {
                if (checks.incrementAndGet() == 1) assertTrue(held.get());
                else {
                    assertFalse(held.get());
                    throw new InstallRejected("GRANT_EXPIRED", "Local test grant was revoked");
                }
            }, () -> {
                assertTrue(held.compareAndSet(false, true));
                return () -> held.set(false);
            }, this::send));
            var pending = pending();
            assertFalse(held.get());
            writeReceipt(pending, "confirmation", "APPROVE", null, KEY);
            assertEquals("GRANT_EXPIRED", failure(blocked));
            assertEquals(WriteLedger.State.NOT_APPLIED, ledger.request(initial).state());
            assertEquals(0, writes.get());
            assertEquals(0, ledger.summary().unknown());
        }
    }

    @Test
    void validatesActualTimeoutAndRejectedResultAcrossRecoveryAndManualReconciliation() throws Exception {
        var expiry = clock.instant().plusSeconds(120);
        var first = action("first", "timeout-after-write", expiry, "alice", ARGUMENTS);
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var inFlight = worker.submit(() -> runtime.execute(first, ARGUMENTS, () -> {}, ADMIT, (key, args) -> {
                send(key, args);
                throw new IOException("Fixture loses its validated result after the service applied the write");
            }));
            var pending = awaitPending("first");
            writeReceipt(pending, "confirmation", "APPROVE", null, KEY);
            assertEquals("WRITE_OUTCOME_UNKNOWN", failure(inFlight));
            assertEquals(1, writes.get());
            var sameIntent = action("retry", "timeout-after-write", expiry, "alice", ARGUMENTS);
            var restarted = new ConfirmedWrites(WriteLedger.initialize(work, "test-tenant", "proof-app", clock), clock, approval);
            assertEquals("WRITE_OUTCOME_UNKNOWN",
                    denied(() -> restarted.execute(sameIntent, ARGUMENTS, () -> {}, ADMIT, this::send)));
            assertEquals(1, writes.get());
            approval.applyReceipt(ledger, writeReceipt(pending, "reconciliation", "APPLIED", EVIDENCE, KEY));
            assertEquals(EVIDENCE, execute(sameIntent).path("outcomeDigest").asText());
            assertEquals(1, writes.get());

            var didNotApply = action("missing-response", "second-intent", expiry, "alice", ARGUMENTS);
            var second = worker.submit(() -> runtime.execute(didNotApply, ARGUMENTS, () -> {}, ADMIT, (key, args) -> {
                throw new IllegalStateException("Fixture raises an unverified response before the service applies");
            }));
            var other = awaitPending("missing-response");
            writeReceipt(other, "confirmation", "APPROVE", null, KEY);
            assertEquals("WRITE_OUTCOME_UNKNOWN", failure(second));
            approval.applyReceipt(ledger, writeReceipt(other, "reconciliation", "NOT_APPLIED", EVIDENCE, KEY));
            var newAttempt = worker.submit(() -> execute(action("rerun", "second-intent", expiry, "alice", ARGUMENTS)));
            var retry = awaitPending("rerun");
            assertNotEquals(other.path("approvalId").asText(), retry.path("approvalId").asText());
            assertEquals(1, writes.get());
            writeReceipt(retry, "confirmation", "APPROVE", null, KEY);
            assertTrue(newAttempt.get(3, TimeUnit.SECONDS).path("applied").asBoolean());
            assertEquals(2, writes.get());
        }
    }

    private JsonNode execute(WriteLedger.Action action) throws Exception {
        return runtime.execute(action, ARGUMENTS, () -> {}, ADMIT, this::send);
    }

    private JsonNode send(String key, JsonNode arguments) throws IOException, InterruptedException {
        URI uri = URI.create("http://127.0.0.1:" + tool.getAddress().getPort() + "/fixture-write");
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2))
                .header("Content-Type", "application/json").header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(arguments.toString())).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("Unverified test tool response");
        return JSON.readTree(response.body());
    }

    private WriteLedger.Action action(String call, String intent, Instant expires, String user, JsonNode arguments) {
        return new WriteLedger.Action("local-stub", "1", RELEASE, "sess-" + user, "run-" + call, call, user,
                ConfirmedWrites.argumentsDigest(arguments), intent != null, intent, expires);
    }

    private JsonNode pending() throws Exception {
        return awaitPending(null);
    }

    private JsonNode awaitPending(String call) throws Exception {
        var directory = work.resolve("spool/pending");
        long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
        while (System.nanoTime() < deadline) {
            try (var files = Files.list(directory)) {
                for (var file : files.filter(path -> path.toString().endsWith(".json")).toList()) {
                    var record = JSON.readTree(file.toFile());
                    if (call == null || call.equals(record.path("callId").asText())) return record;
                }
            }
            Thread.sleep(20);
        }
        throw new IOException("The local pending approval was not published");
    }

    private Path approved(JsonNode pending) {
        return work.resolve("spool/approved").resolve(pending.path("approvalId").asText() + ".json");
    }

    private Path writeReceipt(JsonNode pending, String kind, String decision, String evidence, String key) throws Exception {
        String id = pending.path("approvalId").asText();
        String action = pending.path("actionSha256").asText();
        String instant = clock.instant().toString();
        String payload = String.join("\n", "agent-platform.write-confirmation.v1", kind, id, action, REVIEWER,
                instant, decision, evidence == null ? "" : evidence) + "\n";
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(UTF_8), "HmacSHA256"));
        var record = JSON.createObjectNode().put("kind", kind).put("approvalId", id).put("actionSha256", action)
                .put("reviewer", REVIEWER).put("decidedAt", instant).put("decision", decision)
                .put("mac", HexFormat.of().formatHex(mac.doFinal(payload.getBytes(UTF_8))));
        if (evidence != null) record.put("evidenceSha256", evidence);
        Path target = "confirmation".equals(kind) ? approved(pending) : work.resolve(id + "-review.json");
        Path temporary = Files.createTempFile(target.getParent(), ".receipt-", ".tmp");
        Files.writeString(temporary, record.toString());
        Files.move(temporary, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return target;
    }

    private static String denied(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(InstallRejected.class, action).code();
    }

    private static String failure(Future<?> action) {
        var failed = assertThrows(ExecutionException.class, () -> action.get(3, TimeUnit.SECONDS));
        return org.junit.jupiter.api.Assertions.assertInstanceOf(InstallRejected.class, failed.getCause()).code();
    }

    private final class FixtureClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return now.get(); }
    }
}
