package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WriteLedgerTest {
    private static final String PARAMETERS = "sha256:" + "1".repeat(64);
    private static final String EVIDENCE = "sha256:" + "2".repeat(64);
    private static final String RELEASE = "sha256:" + "3".repeat(64);
    @TempDir Path work;
    private final MutableClock clock = new MutableClock();

    @Test
    void interruptedDispatchRemainsBlockedAcrossProcessesUntilConclusiveReview() throws Exception {
        var ledger = ledger();
        Instant expires = clock.instant().plus(Duration.ofHours(24));
        var first = action("first", "same-intent", expires, "alice", PARAMETERS);
        var pending = ledger.request(first);
        assertEquals("CONFIRMATION_REQUIRED", denied(() -> ledger.claim(pending.id(), first)));
        ledger.decide(pending.id(), PARAMETERS, "local-reviewer", true);
        var dispatch = ledger.claim(pending.id(), first);
        assertEquals(1, ledger.summary().dispatched());
        assertEquals("CONFIRMATION_REQUIRED", denied(() -> ledger.claim(pending.id(), first)));

        var restarted = ledger();
        assertEquals(1, restarted.recoverInterrupted());
        assertEquals(0, restarted.recoverInterrupted());
        assertEquals(1, restarted.summary().unknown());
        var resubmitted = action("second", "same-intent", expires, "alice", PARAMETERS);
        assertEquals(WriteLedger.State.UNKNOWN, restarted.request(resubmitted).state());
        assertEquals("INTENT_BINDING_CONFLICT", denied(() ->
                restarted.request(action("different-owner", "same-intent", expires, "bob", PARAMETERS))));
        assertEquals("INTENT_BINDING_CONFLICT", denied(() ->
                restarted.request(action("different-data", "same-intent", expires, "alice", EVIDENCE))));
        restarted.reconcile(pending.id(), "local-reviewer", false, EVIDENCE);
        assertEquals(0, restarted.summary().unknown());

        var replacement = restarted.request(resubmitted);
        assertEquals(WriteLedger.State.PENDING, replacement.state());
        assertNotEquals(pending.id(), replacement.id());
        assertEquals("CONFIRMATION_REQUIRED", denied(() -> restarted.claim(replacement.id(), resubmitted)));
        restarted.decide(replacement.id(), PARAMETERS, "local-reviewer", true);
        var secondDispatch = restarted.claim(replacement.id(), resubmitted);
        assertNotEquals(dispatch.idempotencyKey(), secondDispatch.idempotencyKey());
        restarted.applied(secondDispatch, EVIDENCE);
        assertEquals(WriteLedger.State.APPLIED, restarted.request(first).state());
        assertEquals(WriteLedger.State.APPLIED,
                restarted.request(action("third", "same-intent", expires, "alice", PARAMETERS)).state());
        assertEquals(WriteLedger.State.PENDING,
                restarted.request(action("fourth", "new-intent", expires, "alice", PARAMETERS)).state());
    }

    @Test
    void expiredUnknownIntentStillBlocksAndUnidentifiedToolsPauseAllWrites() throws Exception {
        var ledger = ledger();
        Instant expires = clock.instant().plus(Duration.ofHours(24));
        var action = action("first", "expires", expires, "alice", PARAMETERS);
        var waiting = ledger.request(action);
        ledger.decide(waiting.id(), PARAMETERS, "reviewer", true);
        ledger.claim(waiting.id(), action);
        ledger.recoverInterrupted();
        clock.plus(Duration.ofHours(25));
        assertEquals(WriteLedger.State.UNKNOWN,
                ledger.request(action("again", "expires", expires, "alice", PARAMETERS)).state());
        ledger.reconcile(waiting.id(), "reviewer", false, EVIDENCE);
        assertEquals("INTENT_EXPIRED", denied(() ->
                ledger.request(action("renew", "expires", expires, "alice", PARAMETERS))));

        var unkeyed = action("unkeyed", null, null, "alice", PARAMETERS);
        var review = ledger.request(unkeyed);
        ledger.decide(review.id(), PARAMETERS, "reviewer", true);
        ledger.claim(review.id(), unkeyed);
        ledger.recoverInterrupted();
        assertEquals("TOOL_RECONCILIATION_REQUIRED", denied(() ->
                ledger.request(action("another", null, null, "bob", PARAMETERS))));
        assertEquals("TOOL_RECONCILIATION_REQUIRED", denied(() ->
                ledger.request(action("keyed", "new", clock.instant().plus(Duration.ofHours(1)), "alice", PARAMETERS))));
        ledger.reconcile(review.id(), "reviewer", true, EVIDENCE);
        assertEquals(WriteLedger.State.APPLIED, ledger.request(unkeyed).state());
    }

    @Test
    void rejectsChangedOrExpiredApprovalAndAllowsExactlyOneConcurrentClaim() throws Exception {
        var ledger = ledger();
        var action = action("first", "distinct", clock.instant().plus(Duration.ofHours(24)), "alice", PARAMETERS);
        var pending = ledger.request(action);
        assertEquals("CONFIRMATION_MISMATCH", denied(() -> ledger.decide(pending.id(), EVIDENCE, "reviewer", true)));
        ledger.decide(pending.id(), PARAMETERS, "reviewer", true);
        assertEquals("CONFIRMATION_MISMATCH", denied(() -> ledger.claim(pending.id(),
                action("first", "distinct", action.intentExpiresAt(), "alice", EVIDENCE))));
        clock.plus(Duration.ofMinutes(15));
        assertEquals("CONFIRMATION_EXPIRED", denied(() -> ledger.claim(pending.id(), action)));
        var replacement = action("retry", "distinct", action.intentExpiresAt(), "alice", PARAMETERS);
        var fresh = ledger.request(replacement);
        ledger.decide(fresh.id(), PARAMETERS, "reviewer", true);
        var secondConnection = ledger();
        Callable<Boolean> first = () -> claim(ledger, fresh.id(), replacement);
        Callable<Boolean> second = () -> claim(secondConnection, fresh.id(), replacement);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var results = workers.invokeAll(List.of(first, second));
            assertNotEquals(results.getFirst().get(), results.getLast().get());
        }
        assertEquals(1, ledger.summary().dispatched());
        assertThrows(InstallRejected.class, () -> WriteLedger.initialize(work, "another-tenant", "proof-app", clock));
    }

    @Test
    void recognizedUnknownOutcomeNeverResendsAnAlreadyEffectiveWrite() throws Exception {
        var downstreamWrites = new AtomicInteger();
        var ledger = ledger();
        Instant expires = clock.instant().plus(Duration.ofHours(1));
        var initial = action("outbound-1", "business-intent", expires, "alice", PARAMETERS);
        var review = ledger.request(initial);
        ledger.decide(review.id(), PARAMETERS, "local-reviewer", true);
        var dispatch = ledger.claim(review.id(), initial);
        downstreamWrites.incrementAndGet();
        ledger.outcomeUnknown(dispatch);

        var retry = action("retry", "business-intent", expires, "alice", PARAMETERS);
        var restarted = ledger();
        assertEquals(WriteLedger.State.UNKNOWN, restarted.request(retry).state());
        assertEquals("CONFIRMATION_MISMATCH", denied(() -> restarted.claim(review.id(), retry)));
        restarted.reconcile(review.id(), "local-reviewer", true, EVIDENCE);
        assertEquals(EVIDENCE, restarted.request(retry).outcomeDigest());
        assertEquals("CONFIRMATION_REQUIRED", denied(() -> restarted.claim(review.id(), initial)));
        assertEquals(1, downstreamWrites.get());
    }

    @Test
    void missingWriteHistoryBlocksPreviouslyProvisionedInstallation() throws Exception {
        ledger();
        Files.move(work.resolve("write-control.sqlite"), work.resolve("moved-state.sqlite"));
        assertEquals("WRITE_LEDGER_UNAVAILABLE", denied(this::ledger));
        assertTrue(Files.notExists(work.resolve("write-control.sqlite")));
    }

    private WriteLedger ledger() throws Exception {
        return WriteLedger.initialize(work, "test-tenant", "proof-app", clock);
    }

    private static WriteLedger.Action action(String call, String intent, Instant expires, String user, String digest) {
        return new WriteLedger.Action("update-profile", "v2", RELEASE, "session-" + call, "run-" + call, call,
                user, digest, intent != null, intent, expires);
    }

    private static boolean claim(WriteLedger ledger, String id, WriteLedger.Action action) throws Exception {
        try {
            assertTrue(ledger.claim(id, action).idempotencyKey().startsWith("dispatch_"));
            return true;
        } catch (InstallRejected rejected) {
            assertEquals("CONFIRMATION_REQUIRED", rejected.code());
            return false;
        }
    }

    private static String denied(org.junit.jupiter.api.function.Executable request) {
        return assertThrows(InstallRejected.class, request).code();
    }

    private static final class MutableClock extends Clock {
        private Instant current = Instant.parse("2026-12-15T00:00:00Z");

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(current, zone); }
        @Override public Instant instant() { return current; }

        private void plus(Duration duration) {
            current = current.plus(duration);
        }
    }
}
