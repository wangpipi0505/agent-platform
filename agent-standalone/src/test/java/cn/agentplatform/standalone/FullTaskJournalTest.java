package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "AGENT_FULL_JOURNAL_TEST_JDBC_URL",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:55492/full_journal")
final class FullTaskJournalTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration LEASE = Duration.ofSeconds(5);
    private static final String DIGEST = "sha256:" + "1".repeat(64);
    private static final String EVIDENCE = "sha256:" + "2".repeat(64);
    private static final String SCHEMA = "/db/agent-runtime/V002__full_task_journal.sql";

    private final FullTaskJournal nodeA = new FullTaskJournal(FullTaskJournalTest::connect);
    private final FullTaskJournal nodeB = new FullTaskJournal(FullTaskJournalTest::connect);

    @BeforeAll
    static void initializeDedicatedDatabase() throws Exception {
        try (var connection = connect(); var statement = connection.createStatement();
                var migration = FullTaskJournalTest.class.getResourceAsStream(SCHEMA)) {
            try (var row = statement.executeQuery("SELECT current_setting('server_version_num')::integer")) {
                assertTrue(row.next());
                assertEquals(16, row.getInt(1) / 10_000);
            }
            statement.execute("CREATE SCHEMA agent_runtime");
            statement.execute(new String(migration.readAllBytes(), UTF_8));
        }
    }

    @Test
    void duplicateSubmissionKeepsOneScopedJobAndRejectsChangedInputsOrCredentials() throws Exception {
        var scope = scope("a", "Alice");
        var input = new FullTaskJournal.TaskInput("AGENT", "Prepare a report", JSON.createObjectNode().put("b", 2).put("a", 1));
        var equivalent = new FullTaskJournal.TaskInput("AGENT", "Prepare a report", JSON.createObjectNode().put("a", 1).put("b", 2));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var first = pool.submit(() -> { start.await(); return nodeA.submit(scope, input); });
            var second = pool.submit(() -> { start.await(); return nodeB.submit(scope, equivalent); });
            start.countDown();
            var job = first.get(5, TimeUnit.SECONDS);
            assertEquals(job.id(), second.get(5, TimeUnit.SECONDS).id());
            assertTrue(nodeB.find(scope.releaseId(), "alice", job.id()).isEmpty());
            assertTrue(nodeB.find(release("b"), scope.userKey(), job.id()).isEmpty());
            assertNotEquals(job.id(), nodeA.submit(scope("a", "alice"), input).id());
            assertNotEquals(job.id(), nodeA.submit(scope("b", "Alice"), input).id());
        }
        rejected("FULL_TASK_REQUEST_CONFLICT", () -> nodeB.submit(scope, input("A different goal")));
        var credentials = JSON.createObjectNode();
        credentials.putObject("item").put("X-Agent-Tool-Grants", "fixture-rejected");
        rejected("FULL_TASK_PAYLOAD_INVALID", () -> nodeA.submit(scope("a", "another"), new FullTaskJournal.TaskInput(
                "AGENT", "test", credentials)));
    }

    @Test
    void competingWorkersClaimOnceAndResumeCompletedStepsAfterDatabaseLeaseExpiry() throws Exception {
        var scope = scope("c", "operator");
        var job = nodeA.submit(scope, input("Prepare two stages"));
        FullTaskJournal.Lease initial;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = pool.submit(() -> { start.await(); return nodeA.claim(scope.releaseId(), "a", Duration.ofMillis(750)); });
            var b = pool.submit(() -> { start.await(); return nodeB.claim(scope.releaseId(), "b", Duration.ofMillis(750)); });
            start.countDown();
            var first = a.get(5, TimeUnit.SECONDS);
            var second = b.get(5, TimeUnit.SECONDS);
            assertNotEquals(first.isPresent(), second.isPresent());
            initial = first.or(() -> second).orElseThrow();
        }
        assertEquals(job.id(), initial.task().id());
        var done = JSON.createObjectNode().put("rows", 2);
        nodeA.saveCheckpoint(initial, "lookup", DIGEST, done);
        nodeA.saveCheckpoint(initial, "lookup", DIGEST, JSON.createObjectNode().put("rows", 2L));
        waitForExpiry(initial);
        var replacement = nodeB.claim(scope.releaseId(), "replacement", LEASE).orElseThrow();
        assertEquals(initial.generation() + 1, replacement.generation());
        assertEquals(done, nodeB.checkpoint(replacement, "lookup", DIGEST).orElseThrow());
        rejected("FULL_TASK_LEASE_LOST", () -> nodeA.saveCheckpoint(initial, "late", DIGEST, done));
        rejected("FULL_TASK_LEASE_LOST", () -> nodeA.renew(initial, LEASE));
        rejected("FULL_CHECKPOINT_CONFLICT", () -> nodeB.checkpoint(replacement, "lookup", EVIDENCE));
        var renewed = nodeB.renew(replacement, LEASE.plusSeconds(1));
        assertTrue(renewed.leaseUntil().isAfter(replacement.leaseUntil()));
        nodeB.finish(renewed, done);
        assertEquals(FullTaskJournal.State.SUCCEEDED, nodeA.find(scope).orElseThrow().state());
        assertEquals(done, nodeA.find(scope).orElseThrow().result());
    }

    @Test
    void anExpiredWorkerCannotCommitEvenWhenItWaitedForTheOriginalLockedRow() throws Exception {
        var scope = scope("d", "operator");
        nodeA.submit(scope, input("Wait on a concurrent transaction"));
        var lease = nodeA.claim(scope.releaseId(), "a", Duration.ofMillis(600)).orElseThrow();
        try (var blocker = connect(); var pool = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("SELECT task_id FROM full_task WHERE task_id=? FOR UPDATE")) {
                lock.setString(1, lease.task().id());
                lock.executeQuery().close();
            }
            var started = new CountDownLatch(1);
            var competing = pool.submit(() -> {
                started.countDown();
                rejected("FULL_TASK_LEASE_LOST", () -> nodeA.saveCheckpoint(lease, "blocked", DIGEST, JSON.nullNode()));
                return null;
            });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            try {
                waitForExpiry(lease);
            } finally {
                blocker.rollback();
            }
            competing.get(5, TimeUnit.SECONDS);
        }
        var replacement = nodeB.claim(scope.releaseId(), "replacement", LEASE).orElseThrow();
        assertTrue(nodeB.checkpoint(replacement, "blocked", DIGEST).isEmpty());
    }

    @Test
    void strandedWritePausesRecoveryAndAConfirmedNotAppliedResultRequiresNewAuthorization() throws Exception {
        var scope = scope("e", "operator");
        nodeA.submit(scope, input("Write once"));
        var first = nodeA.claim(scope.releaseId(), "first", Duration.ofMillis(700)).orElseThrow();
        var calls = new AtomicInteger();
        var authorizations = new AtomicInteger();
        var action = new FullTaskJournal.WriteAction("approve", "1", "intent-one", intentExpiry());
        var original = nodeA.beginWrite(first, "apply", DIGEST, action, authorizations::incrementAndGet).permit();
        nodeA.requireDispatch(first, original);
        rejected("FULL_WRITE_PERMIT_INVALID", () -> nodeA.requireDispatch(first, original));
        calls.incrementAndGet();
        waitForExpiry(first);

        assertTrue(nodeB.claim(scope.releaseId(), "new-worker", LEASE).isEmpty());
        assertEquals(FullTaskJournal.State.AWAITING_RECONCILIATION, nodeB.find(scope).orElseThrow().state());
        rejected("FULL_TASK_LEASE_LOST", () -> nodeA.completeWrite(first, original, JSON.createObjectNode()));
        var newScope = scope("f", "operator");
        nodeB.submit(newScope, input("Simulate retransmission in a later release"));
        var other = nodeB.claim(newScope.releaseId(), "other", LEASE).orElseThrow();
        rejected("WRITE_OUTCOME_UNKNOWN", () -> nodeB.beginWrite(other, "apply", DIGEST, action, authorizations::incrementAndGet));
        rejected("FULL_TASK_AUTHORIZATION_UNAVAILABLE", () -> nodeB.resumeAuthorized(scope, authorizations::incrementAndGet));

        nodeB.reconcile(scope, "apply", original.key(), FullTaskJournal.WriteResolution.NOT_APPLIED, "reviewer", EVIDENCE, null);
        nodeB.reconcile(scope, "apply", original.key(), FullTaskJournal.WriteResolution.NOT_APPLIED, "reviewer", EVIDENCE, null);
        assertEquals(FullTaskJournal.State.AWAITING_AUTHORIZATION, nodeB.find(scope).orElseThrow().state());
        assertTrue(nodeB.claim(scope.releaseId(), "too-early", LEASE).isEmpty());
        rejected("TOOL_GRANT_EXPIRED", () -> nodeB.resumeAuthorized(scope, () -> {
            throw new InstallRejected("TOOL_GRANT_EXPIRED", "test");
        }));
        var renewedGrant = new AtomicInteger();
        nodeB.resumeAuthorized(scope, renewedGrant::incrementAndGet);
        var replacement = nodeB.claim(scope.releaseId(), "replacement", LEASE).orElseThrow();
        rejected("TOOL_GRANT_EXPIRED", () -> nodeB.beginWrite(replacement, "apply", DIGEST, action, () -> {
            throw new InstallRejected("TOOL_GRANT_EXPIRED", "test");
        }));
        var newPermit = nodeB.beginWrite(replacement, "apply", DIGEST, action, authorizations::incrementAndGet).permit();
        assertNotEquals(original.key(), newPermit.key());
        nodeB.requireDispatch(replacement, newPermit);
        calls.incrementAndGet();
        var result = JSON.createObjectNode().put("updated", true);
        nodeB.completeWrite(replacement, newPermit, result);
        nodeB.completeWrite(replacement, newPermit, result);
        rejected("FULL_WRITE_PERMIT_INVALID", () -> nodeB.completeWrite(replacement, newPermit, JSON.nullNode()));
        nodeB.finish(replacement, result);
        var resumedIntent = nodeB.beginWrite(other, "apply", DIGEST, action, authorizations::incrementAndGet);
        assertNull(resumedIntent.permit());
        assertEquals(result, resumedIntent.completedResult());
        assertEquals(2, calls.get());
        assertEquals(3, authorizations.get());
        assertEquals(1, renewedGrant.get());
    }

    @Test
    void anAppliedReconciliationBecomesAReusableCheckpointAndUnscopedAmbiguityPausesTheTool() throws Exception {
        var scope = scope("7", "operator");
        nodeA.submit(scope, input("An unscoped tool"));
        var lease = nodeA.claim(scope.releaseId(), "first", LEASE).orElseThrow();
        var action = new FullTaskJournal.WriteAction("update-record", "1", null, null);
        var permit = nodeA.beginWrite(lease, "write", DIGEST, action, () -> {}).permit();
        nodeA.requireDispatch(lease, permit);
        nodeA.markWriteUnknown(lease, permit);
        assertEquals(FullTaskJournal.State.AWAITING_RECONCILIATION, nodeB.find(scope).orElseThrow().state());
        var other = scope("8", "operator");
        nodeB.submit(other, input("A later tool version"));
        var different = nodeB.claim(other.releaseId(), "second", LEASE).orElseThrow();
        var newAction = new FullTaskJournal.WriteAction("update-record", "2", "another-intent", intentExpiry());
        rejected("TOOL_RECONCILIATION_REQUIRED", () -> nodeB.beginWrite(different, "write", DIGEST, newAction, () -> {}));
        var confirmed = JSON.createObjectNode().put("updated", true);
        nodeB.reconcile(scope, "write", permit.key(), FullTaskJournal.WriteResolution.APPLIED, "reviewer", EVIDENCE, confirmed);
        var resumed = nodeB.claim(scope.releaseId(), "third", LEASE).orElseThrow();
        assertEquals(confirmed, nodeB.checkpoint(resumed, "write", DIGEST).orElseThrow());
        assertNull(nodeB.beginWrite(resumed, "write", DIGEST, action, () -> {}).permit());
        nodeB.finish(resumed, confirmed);
        assertEquals(FullTaskJournal.State.SUCCEEDED, nodeA.find(scope).orElseThrow().state());
        assertFalse(nodeB.beginWrite(different, "write", DIGEST, newAction, () -> {}).permit().key().isBlank());
    }

    @Test
    void parkingForAuthorizationRetainsCompletedCheckpointsAndFencesPriorOwner() throws Exception {
        var scope = scope("9", "operator");
        var task = nodeA.submit(scope, input("Preserve the query and wait for an operator"));
        var first = nodeA.claim(scope.releaseId(), "first", LEASE).orElseThrow();
        nodeA.saveCheckpoint(first, "lookup", DIGEST, JSON.nullNode());
        nodeA.awaitAuthorization(first);
        assertEquals(FullTaskJournal.State.AWAITING_AUTHORIZATION, nodeB.find(scope).orElseThrow().state());
        assertTrue(nodeB.claim(scope.releaseId(), "second", LEASE).isEmpty());
        rejected("FULL_TASK_AUTHORIZATION_UNAVAILABLE", () -> nodeB.resumeAuthorized(scope("9", "another"), () -> {}));
        nodeB.resumeAuthorized(scope, () -> {});
        var second = nodeB.claim(scope.releaseId(), "second", LEASE).orElseThrow();
        assertEquals(task.id(), second.task().id());
        assertTrue(nodeB.checkpoint(second, "lookup", DIGEST).orElseThrow().isNull());
        rejected("FULL_TASK_LEASE_LOST", () -> nodeA.fail(first, "TOOL_GRANT_EXPIRED"));
    }

    @Test
    void aSingleReviewCannotReleaseATaskWithOtherUnresolvedWrites() throws Exception {
        var scope = scope("6", "operator");
        nodeA.submit(scope, input("Two independent writes"));
        var lease = nodeA.claim(scope.releaseId(), "original", LEASE).orElseThrow();
        var approve = new FullTaskJournal.WriteAction("approve-batch", "1", "batch-first", intentExpiry());
        var notify = new FullTaskJournal.WriteAction("notify-owner", "1", "batch-second", intentExpiry());
        var first = nodeA.beginWrite(lease, "approve", DIGEST, approve, () -> {}).permit();
        var second = nodeA.beginWrite(lease, "notify", EVIDENCE, notify, () -> {}).permit();
        nodeA.requireDispatch(lease, first);
        nodeA.requireDispatch(lease, second);
        nodeA.fail(lease, "TASK_INTERRUPTED");
        nodeB.reconcile(scope, "approve", first.key(), FullTaskJournal.WriteResolution.APPLIED, "reviewer", EVIDENCE, JSON.nullNode());
        assertEquals(FullTaskJournal.State.AWAITING_RECONCILIATION, nodeB.find(scope).orElseThrow().state());
        assertTrue(nodeB.claim(scope.releaseId(), "new", LEASE).isEmpty());
        nodeB.reconcile(scope, "notify", second.key(), FullTaskJournal.WriteResolution.NOT_APPLIED, "reviewer", EVIDENCE, null);
        assertEquals(FullTaskJournal.State.AWAITING_AUTHORIZATION, nodeB.find(scope).orElseThrow().state());
    }

    @Test
    void aCrashAfterBookingButBeforeTransportStillRequiresAnOutcomeReview() throws Exception {
        var scope = scope("5", "operator");
        nodeA.submit(scope, input("Stop before opening the tool connection"));
        var first = nodeA.claim(scope.releaseId(), "first", Duration.ofMillis(550)).orElseThrow();
        var action = new FullTaskJournal.WriteAction("archive", "1", null, null);
        var permit = nodeA.beginWrite(first, "write", DIGEST, action, () -> {}).permit();
        rejected("FULL_WRITE_PERMIT_INVALID", () -> nodeA.completeWrite(first, permit, JSON.nullNode()));
        waitForExpiry(first);
        assertTrue(nodeB.claim(scope.releaseId(), "replacement", LEASE).isEmpty());
        assertEquals(FullTaskJournal.State.AWAITING_RECONCILIATION, nodeB.find(scope).orElseThrow().state());
        rejected("FULL_TASK_LEASE_LOST", () -> nodeA.requireDispatch(first, permit));
    }

    private static Connection connect() throws SQLException {
        var connection = DriverManager.getConnection(System.getenv("AGENT_FULL_JOURNAL_TEST_JDBC_URL"), "postgres", "");
        try (var statement = connection.createStatement()) {
            statement.execute("SET search_path TO agent_runtime");
        }
        return connection;
    }

    private static FullTaskJournal.TaskInput input(String goal) {
        return new FullTaskJournal.TaskInput("AGENT", goal, JSON.createObjectNode());
    }

    private static FullTaskJournal.TaskScope scope(String digit, String user) {
        return new FullTaskJournal.TaskScope(release(digit), user, "same-request");
    }

    private static String release(String digit) {
        return "sha256:" + digit.repeat(64);
    }

    private static void waitForExpiry(FullTaskJournal.Lease lease) throws SQLException {
        try (var connection = connect(); var wait = connection.prepareStatement(
                "SELECT pg_sleep(GREATEST(0, extract(epoch FROM (?::timestamptz - clock_timestamp()))) + 0.015)")) {
            wait.setObject(1, OffsetDateTime.ofInstant(lease.leaseUntil(), ZoneOffset.UTC));
            wait.executeQuery().close();
        }
    }

    private static void rejected(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(InstallRejected.class, action).code());
    }

    private static Instant intentExpiry() {
        return Instant.ofEpochMilli(System.currentTimeMillis()).plusSeconds(300);
    }
}
