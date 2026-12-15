package cn.agentplatform.standalone;

import static cn.agentplatform.standalone.FullTaskJournal.lockLease;
import static cn.agentplatform.standalone.FullTaskJournal.prepare;
import static cn.agentplatform.standalone.FullTaskJournal.update;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Local reviewers record facts in the same PostgreSQL database that owns the full dispatch lease. */
final class FullWriteApprovals {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final FullTaskJournal journal;
    private final WriteApproval approval;

    record Review(String id, String state, String bindingDigest, String actionDigest, Instant createdAt, Instant expiresAt,
                  String reviewer, String reviewerFingerprint, Instant reviewedAt, ObjectNode document) {
        ObjectNode view() {
            var view = document.deepCopy().put("state", state).put("actionSha256", actionDigest);
            if (reviewer != null) view.put("reviewer", reviewer).put("decidedAt", reviewedAt.toString());
            return view;
        }
    }

    private record OutcomeReview(FullTaskJournal.TaskScope scope, String stepId, String dispatchKey, String state,
                                 Instant enteredAt, String actionDigest, ObjectNode document) {
        ObjectNode view() {
            return document.deepCopy().put("state", state).put("actionSha256", actionDigest);
        }
    }

    FullWriteApprovals(FullTaskJournal journal, WriteApproval approval) {
        this.journal = journal;
        this.approval = approval;
    }

    Review request(FullTaskJournal.Lease lease, String stepId, ObjectNode binding, Instant intentExpiresAt) throws SQLException {
        if (!approval.available()) throw rejected("CONFIRMATION_REQUIRED", "No local full write reviewer is configured");
        String digest = ConfirmedWrites.argumentsDigest(binding);
        return journal.transaction(connection -> {
            lockLease(connection, lease);
            requireNotDenied(connection, lease, stepId);
            var latest = latest(connection, lease, stepId);
            Instant now = now(connection);
            if (latest != null) {
                verifyBinding(latest, digest);
                if (!"CONSUMED".equals(latest.state())) {
                    requireReviewable(latest, now);
                    return latest;
                }
            }
            Instant expires = now.plus(approval.validity());
            if (intentExpiresAt != null && expires.isAfter(intentExpiresAt)) expires = intentExpiresAt;
            if (!expires.isAfter(now)) throw expired();
            String id = "approval_" + UUID.randomUUID().toString().replace("-", "");
            var document = binding.deepCopy().put("approvalId", id).put("createdAt", now.toString())
                    .put("confirmationExpiresAt", expires.toString());
            String action = ConfirmedWrites.argumentsDigest(document);
            update(connection, """
                    INSERT INTO full_write_approval
                      (approval_id,task_id,step_id,generation,binding_digest,action_digest,review_view,state,created_at,expires_at)
                    VALUES (?,?,?,?,?,?,?::jsonb,'PENDING',?,?)
                    """, id, lease.task().id(), stepId, lease.generation(), digest, action, document.toString(),
                    timestamp(now), timestamp(expires));
            FullTaskJournal.lockLease(connection, lease);
            return new Review(id, "PENDING", digest, action, now, expires, null, null, null, document);
        });
    }

    void publishAndPoll(Review review) throws IOException, SQLException {
        if (!"PENDING".equals(review.state())) return;
        approval.publishPending(review.id(), review.view());
        var receipt = approval.pollVerified(review.id());
        if (receipt != null) record(receipt);
    }

    String consume(Connection connection, FullTaskJournal.Lease lease, String stepId, String bindingDigest)
            throws SQLException {
        requireNotDenied(connection, lease, stepId);
        var review = latest(connection, lease, stepId);
        if (review == null) throw pending();
        verifyBinding(review, bindingDigest);
        if ("CONSUMED".equals(review.state())) throw pending();
        requireReviewable(review, now(connection));
        if (!"APPROVED".equals(review.state())) throw pending();
        if (!review.reviewerFingerprint().equals(approval.reviewerFingerprint(review.reviewer()))) {
            throw rejected("CONFIRMATION_RECEIPT_INVALID", "The approving reviewer is no longer trusted by this runtime");
        }
        if (update(connection, """
                UPDATE full_write_approval SET state='CONSUMED',consumed_at=clock_timestamp()
                WHERE approval_id=? AND generation=? AND state='APPROVED' AND expires_at > clock_timestamp()
                """, review.id(), lease.generation()) != 1) throw expired();
        return review.id();
    }

    List<ObjectNode> pendingViews() throws SQLException {
        return journal.transaction(connection -> {
            var result = new ArrayList<ObjectNode>();
            try (var query = prepare(connection, """
                    SELECT a.* FROM full_write_approval a JOIN full_task t ON t.task_id=a.task_id
                    WHERE a.generation=t.generation AND t.state='RUNNING' AND t.lease_until > clock_timestamp()
                      AND a.state='PENDING' AND a.expires_at > clock_timestamp()
                    ORDER BY a.sequence
                    """); var rows = query.executeQuery()) {
                while (rows.next()) result.add(read(rows).view());
            }
            try (var query = prepare(connection, """
                    SELECT a.*, w.dispatch_key,w.state AS outcome_state,w.created_at AS dispatched_at,
                           t.release_id,t.user_key,t.request_id
                    FROM full_write_attempt w JOIN full_write_approval a ON a.approval_id=w.approval_id
                      JOIN full_task t ON t.task_id=w.task_id
                    WHERE w.state='UNKNOWN' ORDER BY w.sequence
                    """); var rows = query.executeQuery()) {
                while (rows.next()) result.add(readOutcome(rows).view());
            }
            return result;
        });
    }

    ObjectNode applyReceipt(Path file, JsonNode observedResult) throws IOException, SQLException {
        var receipt = approval.readVerified(file);
        if ("confirmation".equals(receipt.kind())) {
            if (observedResult != null) throw invalidReceipt();
            return record(receipt);
        }
        var review = journal.transaction(connection -> {
            var proposed = outcomeReview(connection, receipt.id());
            if (!proposed.actionDigest().equals(receipt.actionSha()) || receipt.time().isBefore(proposed.enteredAt())
                    || receipt.time().isAfter(now(connection))) throw invalidReceipt();
            return proposed;
        });
        return reconcile(review, receipt.id(), receipt.reviewer(), receipt.decision(), receipt.evidence(), observedResult);
    }

    ObjectNode interactiveConfirm(String id, Console terminal) throws SQLException {
        String reviewer = approval.authenticate(terminal);
        var proposed = journal.transaction(connection -> review(connection, id, false));
        if (!"PENDING".equals(proposed.state())) throw rejected("CONFIRMATION_REQUIRED", "This approval is no longer pending");
        terminal.writer().println(proposed.view().toPrettyString());
        terminal.flush();
        String decision = terminal.readLine("Type APPROVE or DENY: ");
        if (!"APPROVE".equals(decision) && !"DENY".equals(decision)) {
            throw rejected("CONFIRMATION_REQUIRED", "Explicit approval or refusal is required");
        }
        return decide(id, proposed.actionDigest(), reviewer, decision, null);
    }

    ObjectNode interactiveReconcile(String id, String evidence, JsonNode observedResult, Console terminal) throws SQLException {
        String reviewer = approval.authenticate(terminal);
        var proposed = journal.transaction(connection -> outcomeReview(connection, id));
        terminal.writer().println(proposed.view().put("evidenceSha256", evidence).toPrettyString());
        terminal.flush();
        String decision = terminal.readLine("Type APPLIED or NOT_APPLIED after verifying the downstream outcome: ");
        return reconcile(proposed, id, reviewer, decision, evidence, observedResult);
    }

    private ObjectNode reconcile(OutcomeReview review, String id, String reviewer, String decision, String evidence,
                                 JsonNode observedResult) throws SQLException {
        if (evidence == null || !evidence.matches("sha256:[a-f0-9]{64}")
                || (!"APPLIED".equals(decision) && !"NOT_APPLIED".equals(decision))) throw invalidReceipt();
        boolean applied = "APPLIED".equals(decision);
        if (applied && (observedResult == null || !evidence.equals(resultDigest(observedResult)))
                || !applied && observedResult != null) throw invalidReceipt();
        journal.reconcile(review.scope(), review.stepId(), review.dispatchKey(), FullTaskJournal.WriteResolution.valueOf(decision),
                reviewer, evidence, observedResult);
        return journal.transaction(connection -> outcomeReview(connection, id).view());
    }

    static String resultDigest(JsonNode observedResult) {
        return ConfirmedWrites.argumentsDigest(JSON.createObjectNode().set("result", observedResult));
    }

    private ObjectNode record(WriteApproval.Receipt receipt) throws SQLException {
        if (!"confirmation".equals(receipt.kind())) throw invalidReceipt();
        return decide(receipt.id(), receipt.actionSha(), receipt.reviewer(), receipt.decision(), receipt.time());
    }

    private ObjectNode decide(String id, String actionDigest, String reviewer, String decision, Instant signedAt)
            throws SQLException {
        return journal.transaction(connection -> {
            var proposed = review(connection, id, true);
            Instant now = now(connection);
            Instant reviewed = signedAt == null ? now : signedAt.truncatedTo(ChronoUnit.MICROS);
            String fingerprint = approval.reviewerFingerprint(reviewer);
            if (fingerprint == null || !proposed.actionDigest().equals(actionDigest) || reviewed.isBefore(proposed.createdAt())
                    || reviewed.isAfter(now)) throw invalidReceipt();
            if (!now.isBefore(proposed.expiresAt()) || !reviewed.isBefore(proposed.expiresAt())) throw expired();
            String state = "APPROVE".equals(decision) ? "APPROVED" : "DENIED";
            if (!"PENDING".equals(proposed.state())) {
                if ((state.equals(proposed.state()) || "APPROVED".equals(state) && "CONSUMED".equals(proposed.state()))
                        && reviewer.equals(proposed.reviewer()) && fingerprint.equals(proposed.reviewerFingerprint())
                        && reviewed.equals(proposed.reviewedAt())) return proposed.view();
                throw invalidReceipt();
            }
            if (update(connection, """
                    UPDATE full_write_approval SET state=?,reviewer=?,reviewer_fingerprint=?,reviewed_at=?
                    WHERE approval_id=? AND state='PENDING' AND expires_at > clock_timestamp()
                    """, state, reviewer, fingerprint, timestamp(reviewed), id) != 1) throw expired();
            return review(connection, id, false).view();
        });
    }

    private static Review latest(Connection connection, FullTaskJournal.Lease lease, String stepId) throws SQLException {
        try (var query = prepare(connection, """
                SELECT * FROM full_write_approval WHERE task_id=? AND step_id=? AND generation=?
                ORDER BY sequence DESC LIMIT 1
                """, lease.task().id(), stepId, lease.generation()); var row = query.executeQuery()) {
            return row.next() ? read(row) : null;
        }
    }

    private static void requireNotDenied(Connection connection, FullTaskJournal.Lease lease, String stepId)
            throws SQLException {
        try (var query = prepare(connection, """
                SELECT 1 FROM full_write_approval WHERE task_id=? AND step_id=? AND state='DENIED' LIMIT 1
                """, lease.task().id(), stepId); var row = query.executeQuery()) {
            if (row.next()) throw rejected("CONFIRMATION_DENIED", "A local reviewer declined this write");
        }
    }

    private static Review review(Connection connection, String id, boolean lockTask) throws SQLException {
        if (id == null || !id.matches("approval_[a-f0-9]{32}")) throw invalidReceipt();
        if (lockTask) {
            // Journal consumption and receipt application both lock the task before touching its approval row.
            try (var lock = prepare(connection, """
                    SELECT t.task_id FROM full_task t JOIN full_write_approval a ON a.task_id=t.task_id
                    WHERE a.approval_id=? FOR UPDATE OF t
                    """, id); var row = lock.executeQuery()) {
                if (!row.next()) throw invalidReceipt();
            }
        }
        try (var query = prepare(connection, """
                SELECT a.* FROM full_write_approval a JOIN full_task t ON t.task_id=a.task_id
                WHERE a.approval_id=? AND a.generation=t.generation AND t.state='RUNNING'
                  AND t.lease_until > clock_timestamp()
                """, id); var row = query.executeQuery()) {
            if (!row.next()) {
                throw rejected("CONFIRMATION_LEASE_CHANGED", "This approval no longer belongs to the active full worker lease");
            }
            return read(row);
        }
    }

    private static Review read(ResultSet row) throws SQLException {
        try {
            return new Review(row.getString("approval_id"), row.getString("state"), row.getString("binding_digest"),
                    row.getString("action_digest"), instant(row, "created_at"), instant(row, "expires_at"),
                    row.getString("reviewer"), row.getString("reviewer_fingerprint"), instant(row, "reviewed_at"),
                    (ObjectNode) JSON.readTree(row.getString("review_view")));
        } catch (IOException invalid) {
            throw new SQLException("Cannot read the durable full write review", invalid);
        }
    }

    private static OutcomeReview outcomeReview(Connection connection, String id) throws SQLException {
        if (id == null || !id.matches("approval_[a-f0-9]{32}")) throw invalidReceipt();
        try (var query = prepare(connection, """
                SELECT a.*, w.dispatch_key,w.state AS outcome_state,w.created_at AS dispatched_at,
                       t.release_id,t.user_key,t.request_id
                FROM full_write_attempt w JOIN full_write_approval a ON a.approval_id=w.approval_id
                  JOIN full_task t ON t.task_id=w.task_id
                WHERE a.approval_id=? AND (w.state='UNKNOWN' OR
                      (w.state IN ('APPLIED','NOT_APPLIED') AND w.operator_id <> 'runtime/pre-transport'))
                """, id); var row = query.executeQuery()) {
            if (!row.next()) throw rejected("WRITE_NOT_UNKNOWN", "No unresolved full write matches this review");
            return readOutcome(row);
        }
    }

    private static OutcomeReview readOutcome(ResultSet row) throws SQLException {
        var review = read(row);
        String key = row.getString("dispatch_key");
        var view = review.document().deepCopy().put("kind", "reconciliation").put("dispatchKey", key)
                .put("approvalActionSha256", review.actionDigest());
        var scope = new FullTaskJournal.TaskScope(row.getString("release_id"), row.getString("user_key"), row.getString("request_id"));
        return new OutcomeReview(scope, row.getString("step_id"), key, row.getString("outcome_state"),
                instant(row, "dispatched_at"), ConfirmedWrites.argumentsDigest(view), view);
    }

    private static Instant now(Connection connection) throws SQLException {
        try (var query = prepare(connection, "SELECT clock_timestamp() AS now"); var row = query.executeQuery()) {
            if (!row.next()) throw new SQLException("Cannot read full write review time");
            return instant(row, "now");
        }
    }

    private static Instant instant(ResultSet row, String field) throws SQLException {
        var value = row.getObject(field, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static void verifyBinding(Review review, String bindingDigest) {
        if (!review.bindingDigest().equals(bindingDigest)) {
            throw rejected("CONFIRMATION_MISMATCH", "The write inputs, endpoint or grant intent changed after review");
        }
    }

    private static void requireReviewable(Review review, Instant now) {
        if ("DENIED".equals(review.state())) {
            throw rejected("CONFIRMATION_DENIED", "A local reviewer declined this write");
        }
        if (!now.isBefore(review.expiresAt())) throw expired();
    }

    private static InstallRejected invalidReceipt() {
        return rejected("CONFIRMATION_RECEIPT_INVALID", "The signed review does not bind this full task action");
    }

    private static InstallRejected pending() {
        return rejected("CONFIRMATION_PENDING", "The full write is waiting for a local reviewer");
    }

    private static InstallRejected expired() {
        return rejected("CONFIRMATION_EXPIRED", "The full write review window expired");
    }

    private static InstallRejected rejected(String code, String message) {
        return new InstallRejected(code, message);
    }
}
