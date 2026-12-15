package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.Closeable;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

final class ConfirmedWrites {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration POLL_INTERVAL = Duration.ofMillis(180);
    private static final String NOT_SENT_PROOF = digest("local-check-rejected-before-transport-v1".getBytes(UTF_8));
    private final WriteLedger ledger;
    private final Clock clock;
    private final WriteApproval approval;

    @FunctionalInterface
    interface Admission {
        Closeable open() throws IOException;
    }

    @FunctionalInterface
    interface Dispatch {
        JsonNode send(String idempotencyKey, JsonNode frozenArguments) throws IOException, InterruptedException;
    }

    ConfirmedWrites(WriteLedger ledger, Clock clock, WriteApproval approval) {
        this.ledger = ledger;
        this.clock = clock;
        this.approval = approval;
    }

    JsonNode execute(WriteLedger.Action action, JsonNode arguments, Runnable verifyGrant, Admission admission,
                     Dispatch dispatch) throws SQLException {
        JsonNode frozen = freezeArguments(arguments);
        if (!digest(frozen.toString().getBytes(UTF_8)).equals(action.argumentsDigest())) {
            throw rejected("CONFIRMATION_MISMATCH", "The tool parameters differ from the frozen confirmation binding");
        }
        var decision = ledger.request(action);
        if (decision.state() == WriteLedger.State.APPLIED) {
            verifyGrant.run();
            return outcome(decision);
        }
        requireReviewable(decision);
        if (!approval.available()) throw rejected("CONFIRMATION_REQUIRED", "No local reviewer is configured");
        var review = ledger.review(decision.id());
        if (!review.action().equals(action)) {
            throw rejected("CONFIRMATION_PENDING", "The original call remains bound to its own confirmation");
        }
        awaitApproval(review);

        var permit = claim(review.decision().id(), action, verifyGrant, admission);
        try {
            // A second check runs after releasing the gate and before entering any outbound adapter.
            verifyGrant.run();
        } catch (RuntimeException denied) {
            recordNotSent(permit);
            throw denied;
        }
        return dispatch(permit, frozen, dispatch);
    }

    private void awaitApproval(WriteLedger.Review initial) throws SQLException {
        String id = initial.decision().id();
        long remaining = Duration.between(clock.instant(), initial.expiresAt()).toNanos();
        long began = System.nanoTime();
        try {
            if (initial.decision().state() == WriteLedger.State.PENDING) approval.publishPending(initial);
            while (true) {
                var review = ledger.review(id);
                requireReviewable(review.decision());
                if (!clock.instant().isBefore(review.expiresAt()) || System.nanoTime() - began >= remaining) {
                    throw rejected("CONFIRMATION_EXPIRED", "The local write confirmation has expired");
                }
                if (review.decision().state() == WriteLedger.State.APPROVED) return;
                approval.poll(ledger, id);
                Thread.sleep(POLL_INTERVAL);
            }
        } catch (IOException unavailable) {
            throw rejected("CONFIRMATION_UNAVAILABLE", "The local write confirmation directory could not be read");
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            throw rejected("CONFIRMATION_INTERRUPTED", "The current run stopped before receiving local confirmation");
        }
    }

    private WriteLedger.Permit claim(String id, WriteLedger.Action action, Runnable verifyGrant, Admission admission)
            throws SQLException {
        WriteLedger.Permit permit = null;
        try (var gate = Objects.requireNonNull(admission.open())) {
            verifyGrant.run();
            // The maintenance gate is held through the durable transition to DISPATCHED.
            permit = ledger.claim(id, action);
        } catch (IOException unavailable) {
            if (permit != null) recordNotSent(permit);
            throw rejected("WRITE_ADMISSION_UNAVAILABLE", "Local write admission is unavailable");
        } catch (RuntimeException denied) {
            if (permit != null) recordNotSent(permit);
            throw denied;
        }
        return permit;
    }

    private JsonNode dispatch(WriteLedger.Permit permit, JsonNode frozen, Dispatch dispatch) {
        try {
            var result = Objects.requireNonNull(dispatch.send(permit.idempotencyKey(), frozen), "unverified tool result");
            var verified = canonical(result);
            ledger.applied(permit, digest(verified.toString().getBytes(UTF_8)));
            return verified;
        } catch (InterruptedException interrupted) {
            recordUnknown(permit);
            Thread.currentThread().interrupt();
            throw outcomeUnknown();
        } catch (IOException | RuntimeException | SQLException unverified) {
            recordUnknown(permit);
            throw outcomeUnknown();
        }
    }

    private void recordNotSent(WriteLedger.Permit permit) {
        try {
            ledger.notSent(permit, NOT_SENT_PROOF);
        } catch (RuntimeException | SQLException unavailable) {
            // Keeping a durable DISPATCHED row blocks retries if even the pre-send refusal could not be persisted.
            throw outcomeUnknown();
        }
    }

    private void recordUnknown(WriteLedger.Permit permit) {
        try {
            ledger.outcomeUnknown(permit);
        } catch (RuntimeException | SQLException unavailable) {
            // The earlier durable DISPATCHED row keeps retries blocked until successful recovery.
        }
    }

    private static void requireReviewable(WriteLedger.Decision decision) {
        switch (decision.state()) {
            case PENDING, APPROVED -> {}
            case UNKNOWN, DISPATCHED -> throw outcomeUnknown();
            case DENIED -> throw rejected("CONFIRMATION_DENIED", "A local reviewer declined this write");
            case APPLIED -> throw rejected("CONFIRMATION_REQUIRED", "The previous write has already been recorded");
            case NOT_APPLIED -> throw rejected("CONFIRMATION_REQUIRED", "A new call and confirmation are required");
        }
    }

    private static JsonNode outcome(WriteLedger.Decision decision) {
        return JSON.createObjectNode().put("status", decision.state().name()).put("replayed", true)
                .put("approvalId", decision.id()).put("outcomeDigest", decision.outcomeDigest());
    }

    static String argumentsDigest(JsonNode arguments) {
        return digest(freezeArguments(arguments).toString().getBytes(UTF_8));
    }

    private static JsonNode freezeArguments(JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) {
            throw rejected("CONFIRMATION_MISMATCH", "A write confirmation requires structured object parameters");
        }
        return canonical(arguments);
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var canonical = JSON.createObjectNode();
            value.properties().stream().sorted(Comparator.comparing(Map.Entry::getKey))
                    .forEach(field -> canonical.set(field.getKey(), canonical(field.getValue())));
            return canonical;
        }
        if (value.isArray()) {
            var canonical = JSON.createArrayNode();
            value.forEach(item -> canonical.add(canonical(item)));
            return canonical;
        }
        return value;
    }

    static String digest(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static InstallRejected outcomeUnknown() {
        return rejected("WRITE_OUTCOME_UNKNOWN", "The prior write may have been applied and requires local reconciliation");
    }

    private static InstallRejected rejected(String code, String message) {
        return new InstallRejected(code, message);
    }
}
