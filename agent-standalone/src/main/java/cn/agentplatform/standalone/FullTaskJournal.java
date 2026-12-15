package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** The full worker journal uses a dedicated PostgreSQL deployment bound to one tenant and application. */
final class FullTaskJournal {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DIGEST = "sha256:[0-9a-f]{64}";
    private static final String IDENTITY = "[A-Za-z0-9_.:-]{1,128}";
    private static final int MAX_PAYLOAD_BYTES = 1_048_576;
    private static final Set<String> AUTH_FIELDS = Set.of("authorization", "proxyauthorization", "cookie",
            "setcookie", "xagenttoolgrants", "xagentsharedkey", "xuserkey", "xapikey", "apikey", "accesstoken",
            "refreshtoken", "password", "passwordref", "clientsecret", "secretref", "toolgrant", "hostgrant",
            "credential", "credentials", "credentialref", "privatekey");
    private static final String SCOPE = "release_id=? AND user_key=? AND request_id=?";
    private static final String LEASE_FENCE = """
            task_id=? AND release_id=? AND user_key=? AND request_id=? AND state='RUNNING'
            AND owner=? AND generation=? AND lease_until > clock_timestamp()
            """;
    private static final String ATTEMPT = """
            SELECT a.*, t.user_key, s.input_digest, s.result AS checkpoint
            FROM full_write_attempt a JOIN full_task t ON t.task_id=a.task_id
              JOIN full_task_step s ON s.task_id=a.task_id AND s.step_id=a.step_id
            """;

    @FunctionalInterface
    interface Connections {
        Connection open() throws SQLException;
    }

    @FunctionalInterface
    interface Transaction<T> {
        T run(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    interface ApprovalGate {
        String consume(Connection connection) throws SQLException;
    }

    enum State { QUEUED, RUNNING, AWAITING_AUTHORIZATION, AWAITING_RECONCILIATION, SUCCEEDED, FAILED }
    enum WriteResolution { APPLIED, NOT_APPLIED }

    record TaskScope(String releaseId, String userKey, String requestId) {
        TaskScope {
            requireDigest(releaseId);
            if (userKey == null || userKey.isEmpty() || userKey.length() > 128
                    || !userKey.chars().allMatch(c -> c >= 33 && c <= 126 && c != ',')
                    || requestId == null || requestId.isBlank() || requestId.length() > 48
                    || requestId.chars().anyMatch(Character::isISOControl)) {
                throw rejected("FULL_TASK_SCOPE_INVALID", "The task requires an authenticated user and request identifier");
            }
        }
    }

    record TaskInput(String mode, String goal, JsonNode inputs) {
        TaskInput {
            if (!("PLAN".equals(mode) || "AGENT".equals(mode)) || goal == null || goal.isBlank()
                    || goal.length() > MAX_PAYLOAD_BYTES || inputs == null || !inputs.isObject()) throw invalidPayload();
            checkPayload(inputs, 0);
            inputs = inputs.deepCopy();
        }

        @Override
        public JsonNode inputs() {
            return inputs.deepCopy();
        }

        private JsonNode document() {
            return JSON.createObjectNode().put("mode", mode).put("goal", goal).set("inputs", inputs);
        }
    }

    record Task(String id, TaskScope scope, TaskInput input, State state, Instant createdAt, Instant updatedAt,
                JsonNode result, String failureCode) {}
    record Lease(Task task, String workerId, long generation, Instant leaseUntil) {}

    record WriteAction(String tool, String toolVersion, String intentId, Instant intentExpiresAt) {
        WriteAction {
            if (tool == null || !tool.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
                    || toolVersion == null || !toolVersion.matches("[1-9][0-9]{0,9}")
                    || (intentId == null) != (intentExpiresAt == null)
                    || (intentId != null && !intentId.matches(IDENTITY))) {
                throw rejected("FULL_WRITE_ACTION_INVALID", "A write requires a frozen skill version and a valid intent binding");
            }
            if (intentExpiresAt != null) intentExpiresAt = Instant.ofEpochMilli(intentExpiresAt.toEpochMilli());
        }

        private String digest() {
            var metadata = JSON.createObjectNode().put("tool", tool).put("version", toolVersion);
            if (intentId != null) metadata.put("intentId", intentId).put("intentExpiresAt", intentExpiresAt.toString());
            return ConfirmedWrites.argumentsDigest(metadata);
        }
    }

    record WritePermit(String stepId, String key, long generation) {}
    record WriteAdmission(WritePermit permit, JsonNode completedResult) {}

    private record Step(String kind, String inputDigest, String actionDigest, JsonNode result) {}
    private record Attempt(String user, String inputDigest, String toolVersion, Instant expiresAt,
                           String state, JsonNode checkpoint) {}

    private final Connections connections;

    FullTaskJournal(Connections connections) {
        this.connections = Objects.requireNonNull(connections);
    }

    Task submit(TaskScope scope, TaskInput input) throws SQLException {
        return transaction(connection -> submit(connection, scope, input));
    }

    /** Joins full session admission so the visible task and its durable execution entry share a commit. */
    Task submit(Connection connection, TaskScope scope, TaskInput input) throws SQLException {
        var document = input.document();
        String payload = payload(document);
        String digest = ConfirmedWrites.argumentsDigest(document);
        update(connection, """
                INSERT INTO full_task (task_id,release_id,user_key,request_id,input_digest,task_input)
                VALUES (?,?,?,?,?,?::jsonb) ON CONFLICT (release_id,user_key,request_id) DO NOTHING
                """, "task-" + randomId().substring(0, 20), scope.releaseId(), scope.userKey(), scope.requestId(),
                digest, payload);
        try (var query = prepare(connection, "SELECT * FROM full_task WHERE " + SCOPE,
                scope.releaseId(), scope.userKey(), scope.requestId()); var row = query.executeQuery()) {
            if (!row.next()) throw new SQLException("Task identity could not be read in the admission transaction");
            if (!digest.equals(row.getString("input_digest"))) {
                throw rejected("FULL_TASK_REQUEST_CONFLICT", "The request identifier already binds different task inputs");
            }
            return readTask(row);
        }
    }

    Optional<Task> find(TaskScope scope) throws SQLException {
        try (var connection = connections.open()) {
            return selectTask(connection, "SELECT * FROM full_task WHERE " + SCOPE,
                    scope.releaseId(), scope.userKey(), scope.requestId());
        }
    }

    Optional<Task> find(String releaseId, String userKey, String taskId) throws SQLException {
        try (var connection = connections.open()) {
            return selectTask(connection, "SELECT * FROM full_task WHERE release_id=? AND user_key=? AND task_id=?",
                    releaseId, userKey, taskId);
        }
    }

    Optional<Lease> claim(String releaseId, String workerId, Duration duration) throws SQLException {
        requireDigest(releaseId);
        return claim(workerId, duration, """
                SELECT * FROM full_task WHERE release_id=? AND
                  (state='QUEUED' OR (state='RUNNING' AND lease_until <= clock_timestamp()))
                ORDER BY created_at,task_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, releaseId);
    }

    Optional<Lease> claim(TaskScope scope, String workerId, Duration duration) throws SQLException {
        return claim(workerId, duration, "SELECT * FROM full_task WHERE " + SCOPE + " " + """
                AND (state='QUEUED' OR (state='RUNNING' AND lease_until <= clock_timestamp()))
                FOR UPDATE SKIP LOCKED
                """, scope.releaseId(), scope.userKey(), scope.requestId());
    }

    private Optional<Lease> claim(String workerId, Duration duration, String selection, Object... parameters)
            throws SQLException {
        requireIdentity(workerId);
        long millis = leaseMillis(duration);
        return transaction(connection -> {
            // Other workers skip locked candidates. A lease is reclaimed only from database time.
            var selected = selectTask(connection, selection, parameters);
            if (selected.isEmpty()) return Optional.empty();
            var task = selected.orElseThrow();
            if (hasUnresolvedWrites(connection, task.id())) {
                parkWrites(connection, task.id());
                update(connection, """
                        UPDATE full_task SET state='AWAITING_RECONCILIATION',
                          owner=NULL,lease_until=NULL,updated_at=clock_timestamp() WHERE task_id=?
                        """, task.id());
                return Optional.empty();
            }
            try (var claim = prepare(connection, """
                    UPDATE full_task SET state='RUNNING',owner=?,generation=generation+1,
                      lease_until=clock_timestamp() + (? * interval '1 millisecond'),updated_at=clock_timestamp()
                    WHERE task_id=? RETURNING *
                    """, workerId, millis, task.id()); var row = claim.executeQuery()) {
                if (!row.next()) throw new SQLException("Locked task could not be claimed");
                return Optional.of(readLease(row));
            }
        });
    }

    Lease renew(Lease lease, Duration duration) throws SQLException {
        long millis = leaseMillis(duration);
        return transaction(connection -> {
            lockLease(connection, lease);
            try (var renewal = prepare(connection, """
                    UPDATE full_task SET lease_until=GREATEST(lease_until, clock_timestamp() + (? * interval '1 millisecond')),
                      updated_at=clock_timestamp() WHERE
                    """ + LEASE_FENCE + " RETURNING *", withLease(lease, millis));
                    var row = renewal.executeQuery()) {
                if (!row.next()) throw lostLease();
                return readLease(row);
            }
        });
    }

    void awaitAuthorization(Lease lease) throws SQLException {
        transaction(connection -> {
            awaitAuthorization(connection, lease);
            return null;
        });
    }

    void awaitAuthorization(Connection connection, Lease lease) throws SQLException {
        lockLease(connection, lease);
        boolean unresolved = hasUnresolvedWrites(connection, lease.task().id());
        if (unresolved) parkWrites(connection, lease.task().id());
        settleTask(connection, lease, unresolved ? State.AWAITING_RECONCILIATION : State.AWAITING_AUTHORIZATION, null, null);
    }

    void declinePlan(Connection connection, TaskScope scope, String run, String code) throws SQLException {
        // A session turn may reuse a request ID. Only the task bound to this run can be settled.
        update(connection, "UPDATE full_task SET state='FAILED',failure_code=?,updated_at=clock_timestamp() WHERE "
                + SCOPE + " AND task_input->'inputs'->>'runId'=? AND state IN ('AWAITING_AUTHORIZATION','QUEUED')",
                code, scope.releaseId(), scope.userKey(), scope.requestId(), run);
    }

    /** A protected host adapter must validate the new grant for this exact task before releasing the queue entry. */
    void resumeAuthorized(TaskScope scope, Runnable authorize) throws SQLException {
        Objects.requireNonNull(authorize);
        transaction(connection -> {
            var task = selectTask(connection, "SELECT * FROM full_task WHERE " + SCOPE + " FOR UPDATE",
                    scope.releaseId(), scope.userKey(), scope.requestId()).orElseThrow(FullTaskJournal::noAuthorizationWait);
            if (task.state() != State.AWAITING_AUTHORIZATION && task.state() != State.QUEUED) throw noAuthorizationWait();
            authorize.run();
            if (task.state() == State.AWAITING_AUTHORIZATION) {
                update(connection, "UPDATE full_task SET state='QUEUED',updated_at=clock_timestamp() WHERE task_id=?", task.id());
            }
            return null;
        });
    }

    Optional<JsonNode> checkpoint(Lease lease, String stepId, String inputDigest) throws SQLException {
        requireStep(stepId, inputDigest);
        return transaction(connection -> {
            lockLease(connection, lease);
            var step = selectStep(connection, lease.task().id(), stepId);
            if (step != null && !inputDigest.equals(step.inputDigest())) throw checkpointConflict();
            return step == null ? Optional.empty() : Optional.ofNullable(step.result());
        });
    }

    void saveCheckpoint(Lease lease, String stepId, String inputDigest, JsonNode result) throws SQLException {
        requireStep(stepId, inputDigest);
        String safe = payload(result);
        transaction(connection -> {
            lockLease(connection, lease);
            String taskId = lease.task().id();
            var prior = selectStep(connection, taskId, stepId);
            if (prior == null) {
                update(connection, """
                        INSERT INTO full_task_step (task_id,step_id,input_digest,kind,result,completed_at)
                        VALUES (?,?,?,'READ',?::jsonb,clock_timestamp())
                        """, taskId, stepId, inputDigest, safe);
            } else if (!"READ".equals(prior.kind()) || !inputDigest.equals(prior.inputDigest()) || !exists(connection, """
                    SELECT 1 FROM full_task_step WHERE task_id=? AND step_id=? AND result=?::jsonb
                    """, taskId, stepId, safe)) {
                throw checkpointConflict();
            }
            touchLease(connection, lease);
            return null;
        });
    }

    // V002 repository tests exercise this path before V004 requires a consumed approval on every attempt.
    WriteAdmission beginWrite(Lease lease, String stepId, String inputDigest, WriteAction action, Runnable authorize)
            throws SQLException {
        return beginWrite(lease, stepId, inputDigest, action, authorize, null);
    }

    WriteAdmission beginConfirmedWrite(Lease lease, String stepId, String inputDigest, WriteAction action,
                                       Runnable authorize, ApprovalGate approval) throws SQLException {
        return beginWrite(lease, stepId, inputDigest, action, authorize, Objects.requireNonNull(approval));
    }

    private WriteAdmission beginWrite(Lease lease, String stepId, String inputDigest, WriteAction action,
                                      Runnable authorize, ApprovalGate approval) throws SQLException {
        requireStep(stepId, inputDigest);
        Objects.requireNonNull(authorize);
        String actionDigest = action.digest();
        return transaction(connection -> {
            lockLease(connection, lease);
            var task = lease.task();
            var step = selectStep(connection, task.id(), stepId);
            if (step != null) {
                if (!"WRITE".equals(step.kind()) || !inputDigest.equals(step.inputDigest())
                        || !actionDigest.equals(step.actionDigest())) throw checkpointConflict();
                if (step.result() != null) {
                    authorize.run();
                    touchLease(connection, lease);
                    return new WriteAdmission(null, step.result());
                }
            }
            // One tool lock orders intent decisions across runs and releases. The dedicated database owns the namespace.
            try (var lock = prepare(connection, "SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                    "agent_runtime/full_write/" + action.tool()); var row = lock.executeQuery()) {
                if (!row.next()) throw new SQLException("Cannot acquire tool intent lock");
            }
            var prior = priorIntent(connection, task.scope(), inputDigest, action);
            if (prior == null || prior.checkpoint() == null) {
                requireWriteAvailable(connection, task.id(), stepId, action);
                if (action.intentExpiresAt() != null) requireFreshIntent(connection, action.intentExpiresAt());
            }
            touchLease(connection, lease);
            authorize.run();
            if (step == null) {
                update(connection, """
                        INSERT INTO full_task_step (task_id,step_id,input_digest,kind,action_digest)
                        VALUES (?,?,?,'WRITE',?)
                        """, task.id(), stepId, inputDigest, actionDigest);
            }
            if (prior != null && prior.checkpoint() != null) {
                completeStep(connection, task.id(), stepId, payload(prior.checkpoint()));
                touchLease(connection, lease);
                return new WriteAdmission(null, prior.checkpoint());
            }
            var permit = new WritePermit(stepId, "full-write-" + randomId(), lease.generation());
            recordDispatch(connection, lease, permit, action, approval);
            touchLease(connection, lease);
            return new WriteAdmission(permit, null);
        });
    }

    private static void recordDispatch(Connection connection, Lease lease, WritePermit permit, WriteAction action,
                                       ApprovalGate approval) throws SQLException {
        if (approval == null) {
            update(connection, """
                    INSERT INTO full_write_attempt
                      (dispatch_key,task_id,step_id,generation,tool,tool_version,intent_id,intent_expires_at,state)
                    VALUES (?,?,?,?,?,?,?,?,'DISPATCHED')
                    """, permit.key(), lease.task().id(), permit.stepId(), lease.generation(), action.tool(),
                    action.toolVersion(), action.intentId(), timestamp(action.intentExpiresAt()));
            return;
        }
        // Consuming the approved fact and inserting the attempt commit together with the same lease fence.
        String approvalId = approval.consume(connection);
        update(connection, """
                INSERT INTO full_write_attempt
                  (dispatch_key,task_id,step_id,generation,tool,tool_version,intent_id,intent_expires_at,state,approval_id)
                VALUES (?,?,?,?,?,?,?,?,'DISPATCHED',?)
                """, permit.key(), lease.task().id(), permit.stepId(), lease.generation(), action.tool(),
                action.toolVersion(), action.intentId(), timestamp(action.intentExpiresAt()), approvalId);
    }

    /** The adapter checks fresh authorization again immediately before transport and sends this key with idempotent writes. */
    void requireDispatch(Lease lease, WritePermit permit) throws SQLException {
        requireDispatch(lease, permit, false);
    }

    void requireConfirmedDispatch(Lease lease, WritePermit permit) throws SQLException {
        requireDispatch(lease, permit, true);
    }

    private void requireDispatch(Lease lease, WritePermit permit, boolean requireApproval) throws SQLException {
        transaction(connection -> {
            lockLease(connection, lease);
            checkPermit(lease, permit);
            String sql = """
                    UPDATE full_write_attempt SET dispatch_authorized_at=clock_timestamp()
                    WHERE task_id=? AND step_id=? AND dispatch_key=? AND generation=? AND state='DISPATCHED'
                      AND dispatch_authorized_at IS NULL AND (intent_expires_at IS NULL OR intent_expires_at > clock_timestamp())
                    """;
            if (requireApproval) sql += """
                    AND EXISTS (SELECT 1 FROM full_write_approval review
                        WHERE review.approval_id=full_write_attempt.approval_id AND review.state='CONSUMED'
                          AND review.expires_at > clock_timestamp())
                    """;
            if (update(connection, sql, lease.task().id(), permit.stepId(), permit.key(), permit.generation()) != 1) throw invalidPermit();
            touchLease(connection, lease);
            return null;
        });
    }

    void recordPreTransportRefusal(Lease lease, WritePermit permit, String evidenceDigest) throws SQLException {
        requireDigest(evidenceDigest);
        transaction(connection -> {
            lockLease(connection, lease);
            checkPermit(lease, permit);
            if (update(connection, """
                    UPDATE full_write_attempt SET state='NOT_APPLIED',settled_at=clock_timestamp(),
                      operator_id='runtime/pre-transport',evidence_digest=?
                    WHERE task_id=? AND step_id=? AND dispatch_key=? AND generation=? AND state='DISPATCHED'
                    """, evidenceDigest, lease.task().id(), permit.stepId(), permit.key(), permit.generation()) != 1) {
                throw invalidPermit();
            }
            touchLease(connection, lease);
            return null;
        });
    }

    void completeWrite(Lease lease, WritePermit permit, JsonNode result) throws SQLException {
        String safe = payload(result);
        transaction(connection -> {
            lockLease(connection, lease);
            checkPermit(lease, permit);
            String taskId = lease.task().id();
            int applied = update(connection, """
                    UPDATE full_write_attempt SET state='APPLIED',settled_at=clock_timestamp()
                    WHERE task_id=? AND step_id=? AND dispatch_key=? AND generation=? AND state='DISPATCHED'
                      AND dispatch_authorized_at IS NOT NULL
                    """, taskId, permit.stepId(), permit.key(), permit.generation());
            if (applied == 1) {
                completeStep(connection, taskId, permit.stepId(), safe);
            } else if (!exists(connection, ATTEMPT + """
                    WHERE a.task_id=? AND a.step_id=? AND a.dispatch_key=? AND a.generation=? AND a.state='APPLIED'
                      AND a.dispatch_authorized_at IS NOT NULL AND s.result=?::jsonb
                    """, taskId, permit.stepId(), permit.key(), permit.generation(), safe)) {
                throw invalidPermit();
            }
            touchLease(connection, lease);
            return null;
        });
    }

    void markWriteUnknown(Lease lease, WritePermit permit) throws SQLException {
        transaction(connection -> {
            lockLease(connection, lease);
            checkPermit(lease, permit);
            String taskId = lease.task().id();
            if (!exists(connection, """
                    SELECT 1 FROM full_write_attempt WHERE task_id=? AND step_id=? AND dispatch_key=?
                      AND generation=? AND state='DISPATCHED'
                    """, taskId, permit.stepId(), permit.key(), permit.generation())) throw invalidPermit();
            parkWrites(connection, taskId);
            settleTask(connection, lease, State.AWAITING_RECONCILIATION, null, null);
            return null;
        });
    }

    void reconcile(TaskScope scope, String stepId, String key, WriteResolution resolution, String operator,
                   String evidenceDigest, JsonNode result) throws SQLException {
        requireIdentity(operator);
        requireDigest(evidenceDigest);
        Objects.requireNonNull(resolution);
        if (resolution == WriteResolution.NOT_APPLIED && result != null) throw invalidPayload();
        String safe = resolution == WriteResolution.APPLIED ? payload(result) : null;
        transaction(connection -> {
            var task = selectTask(connection, "SELECT * FROM full_task WHERE " + SCOPE + " FOR UPDATE",
                    scope.releaseId(), scope.userKey(), scope.requestId()).orElseThrow(FullTaskJournal::reviewUnavailable);
            if (task.state() != State.AWAITING_RECONCILIATION || update(connection, """
                    UPDATE full_write_attempt SET state=?,operator_id=?,evidence_digest=?,settled_at=clock_timestamp()
                    WHERE task_id=? AND step_id=? AND dispatch_key=? AND state='UNKNOWN'
                    """, resolution.name(), operator, evidenceDigest, task.id(), stepId, key) != 1) {
                if (exists(connection, ATTEMPT + """
                        WHERE a.task_id=? AND a.step_id=? AND a.dispatch_key=? AND a.state=?
                          AND a.operator_id=? AND a.evidence_digest=? AND (?::jsonb IS NULL OR s.result=?::jsonb)
                        """, task.id(), stepId, key, resolution.name(), operator, evidenceDigest, safe, safe)) return null;
                throw reviewUnavailable();
            }
            if (safe != null) completeStep(connection, task.id(), stepId, safe);
            if (!hasUnresolvedWrites(connection, task.id())) {
                boolean retryNeedsAuthorization = exists(connection, ATTEMPT + """
                        WHERE a.task_id=? AND a.state='NOT_APPLIED' AND s.result IS NULL LIMIT 1
                        """, task.id());
                update(connection, """
                        UPDATE full_task SET state=?,updated_at=clock_timestamp() WHERE task_id=?
                        """, retryNeedsAuthorization ? State.AWAITING_AUTHORIZATION.name() : State.QUEUED.name(), task.id());
            }
            return null;
        });
    }

    void finish(Lease lease, JsonNode result) throws SQLException {
        transaction(connection -> {
            finish(connection, lease, result);
            return null;
        });
    }

    void finish(Connection connection, Lease lease, JsonNode result) throws SQLException {
        String safe = payload(result);
        lockLease(connection, lease);
        if (exists(connection, "SELECT 1 FROM full_task_step WHERE task_id=? AND result IS NULL LIMIT 1",
                lease.task().id())) {
            throw rejected("FULL_CHECKPOINT_INCOMPLETE", "The task still has an incomplete write");
        }
        settleTask(connection, lease, State.SUCCEEDED, safe, null);
    }

    void fail(Lease lease, String code) throws SQLException {
        transaction(connection -> fail(connection, lease, code));
    }

    State fail(Connection connection, Lease lease, String code) throws SQLException {
        if (code == null || !code.matches("[A-Z][A-Z0-9_]{1,79}")) {
            throw rejected("FULL_TASK_FAILURE_INVALID", "Store only a bounded failure code");
        }
        lockLease(connection, lease);
        if (hasUnresolvedWrites(connection, lease.task().id())) {
            parkWrites(connection, lease.task().id());
            settleTask(connection, lease, State.AWAITING_RECONCILIATION, null, null);
            return State.AWAITING_RECONCILIATION;
        }
        settleTask(connection, lease, State.FAILED, null, code);
        return State.FAILED;
    }

    private static Attempt priorIntent(Connection connection, TaskScope scope, String inputDigest, WriteAction action)
            throws SQLException {
        if (action.intentId() == null) return null;
        try (var query = prepare(connection, ATTEMPT + " WHERE a.tool=? AND a.intent_id=? ORDER BY a.sequence DESC LIMIT 1",
                action.tool(), action.intentId()); var row = query.executeQuery()) {
            if (!row.next()) return null;
            var prior = new Attempt(row.getString("user_key"), row.getString("input_digest"), row.getString("tool_version"),
                    time(row, "intent_expires_at"), row.getString("state"), json(row.getString("checkpoint")));
            if (!scope.userKey().equals(prior.user()) || !inputDigest.equals(prior.inputDigest())
                    || !action.toolVersion().equals(prior.toolVersion()) || !action.intentExpiresAt().equals(prior.expiresAt())) {
                throw rejected("INTENT_BINDING_CONFLICT", "The write intent already has a different frozen binding");
            }
            if ("DISPATCHED".equals(prior.state()) || "UNKNOWN".equals(prior.state())) throw unknownOutcome();
            return prior;
        }
    }

    private static void requireWriteAvailable(Connection connection, String taskId, String stepId, WriteAction action)
            throws SQLException {
        if (exists(connection, """
                SELECT 1 FROM full_write_attempt WHERE task_id=? AND step_id=? AND state IN ('DISPATCHED','UNKNOWN')
                """, taskId, stepId)) throw unknownOutcome();
        if (exists(connection, """
                SELECT 1 FROM full_write_attempt WHERE tool=? AND state IN ('DISPATCHED','UNKNOWN')
                  AND (intent_id IS NULL OR ?::text IS NULL OR intent_id=?) LIMIT 1
                """, action.tool(), action.intentId(), action.intentId())) {
            throw rejected("TOOL_RECONCILIATION_REQUIRED", "A prior call on this tool requires reconciliation");
        }
    }

    private static void requireFreshIntent(Connection connection, Instant expiresAt) throws SQLException {
        if (!exists(connection, "SELECT 1 WHERE ?::timestamptz > clock_timestamp()", timestamp(expiresAt))) {
            throw rejected("INTENT_EXPIRED", "The write intent must be renewed or reconciled");
        }
        if (!exists(connection, "SELECT 1 WHERE ?::timestamptz <= clock_timestamp() + interval '24 hours'", timestamp(expiresAt))) {
            throw rejected("INTENT_INVALID", "The write intent expiry exceeds the deployment limit");
        }
    }

    private static void completeStep(Connection connection, String taskId, String stepId, String safe) throws SQLException {
        if (update(connection, """
                UPDATE full_task_step SET result=?::jsonb,completed_at=clock_timestamp()
                WHERE task_id=? AND step_id=? AND kind='WRITE' AND result IS NULL
                """, safe, taskId, stepId) != 1) throw checkpointConflict();
    }

    private static Step selectStep(Connection connection, String taskId, String stepId) throws SQLException {
        try (var query = prepare(connection, """
                SELECT kind,input_digest,action_digest,result FROM full_task_step WHERE task_id=? AND step_id=?
                """, taskId, stepId); var row = query.executeQuery()) {
            return row.next() ? new Step(row.getString("kind"), row.getString("input_digest"),
                    row.getString("action_digest"), json(row.getString("result"))) : null;
        }
    }

    private static boolean hasUnresolvedWrites(Connection connection, String taskId) throws SQLException {
        return exists(connection, "SELECT 1 FROM full_write_attempt WHERE task_id=? AND state IN ('DISPATCHED','UNKNOWN') LIMIT 1",
                taskId);
    }

    private static void parkWrites(Connection connection, String taskId) throws SQLException {
        update(connection, "UPDATE full_write_attempt SET state='UNKNOWN' WHERE task_id=? AND state='DISPATCHED'", taskId);
    }

    static void lockLease(Connection connection, Lease lease) throws SQLException {
        var scope = lease.task().scope();
        // Recheck time after acquiring the row lock. Time can expire while a worker waits for a transaction.
        if (!exists(connection, "SELECT 1 FROM full_task WHERE task_id=? AND " + SCOPE + " FOR UPDATE",
                lease.task().id(), scope.releaseId(), scope.userKey(), scope.requestId())
                || !exists(connection, "SELECT 1 FROM full_task WHERE " + LEASE_FENCE, withLease(lease))) throw lostLease();
    }

    private static void touchLease(Connection connection, Lease lease) throws SQLException {
        if (update(connection, "UPDATE full_task SET updated_at=clock_timestamp() WHERE " + LEASE_FENCE,
                withLease(lease)) != 1) throw lostLease();
    }

    private static void settleTask(Connection connection, Lease lease, State state, String result, String code)
            throws SQLException {
        if (update(connection, """
                UPDATE full_task SET state=?, result=?::jsonb,failure_code=?,owner=NULL,lease_until=NULL,
                   updated_at=clock_timestamp() WHERE
                """ + LEASE_FENCE, withLease(lease, state.name(), result, code)) != 1) throw lostLease();
    }

    private static Object[] withLease(Lease lease, Object... leading) {
        var task = lease.task();
        var scope = task.scope();
        var result = java.util.Arrays.copyOf(leading, leading.length + 6);
        result[leading.length] = task.id();
        result[leading.length + 1] = scope.releaseId();
        result[leading.length + 2] = scope.userKey();
        result[leading.length + 3] = scope.requestId();
        result[leading.length + 4] = lease.workerId();
        result[leading.length + 5] = lease.generation();
        return result;
    }

    private static void checkPermit(Lease lease, WritePermit permit) {
        if (permit == null || permit.generation() != lease.generation()) throw invalidPermit();
    }

    private static Optional<Task> selectTask(Connection connection, String sql, Object... parameters) throws SQLException {
        try (var query = prepare(connection, sql, parameters); var row = query.executeQuery()) {
            return row.next() ? Optional.of(readTask(row)) : Optional.empty();
        }
    }

    private static Task readTask(ResultSet row) throws SQLException {
        var scope = new TaskScope(row.getString("release_id"), row.getString("user_key"), row.getString("request_id"));
        var input = json(row.getString("task_input"));
        return new Task(row.getString("task_id"), scope,
                new TaskInput(input.path("mode").textValue(), input.path("goal").textValue(), input.path("inputs")),
                State.valueOf(row.getString("state")), time(row, "created_at"), time(row, "updated_at"),
                json(row.getString("result")), row.getString("failure_code"));
    }

    private static Lease readLease(ResultSet row) throws SQLException {
        return new Lease(readTask(row), row.getString("owner"), row.getLong("generation"), time(row, "lease_until"));
    }

    private static OffsetDateTime timestamp(Instant time) {
        return time == null ? null : OffsetDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static JsonNode json(String text) throws SQLException {
        try {
            return text == null ? null : JSON.readTree(text);
        } catch (IOException invalid) {
            throw new SQLException("Cannot read a durable task document", invalid);
        }
    }

    <T> T transaction(Transaction<T> work) throws SQLException {
        try (var connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    private static boolean exists(Connection connection, String sql, Object... parameters) throws SQLException {
        try (var query = prepare(connection, sql, parameters); var row = query.executeQuery()) {
            return row.next();
        }
    }

    static int update(Connection connection, String sql, Object... parameters) throws SQLException {
        try (var statement = prepare(connection, sql, parameters)) {
            return statement.executeUpdate();
        }
    }

    static PreparedStatement prepare(Connection connection, String sql, Object... parameters) throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            for (int index = 0; index < parameters.length; index++) statement.setObject(index + 1, parameters[index]);
            return statement;
        } catch (SQLException | RuntimeException failure) {
            try {
                statement.close();
            } catch (SQLException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    private static long leaseMillis(Duration duration) {
        if (duration == null || duration.compareTo(Duration.ofMillis(1)) < 0
                || duration.compareTo(Duration.ofMinutes(5)) > 0) {
            throw rejected("FULL_TASK_LEASE_INVALID", "The worker lease must be between one millisecond and five minutes");
        }
        return duration.toMillis();
    }

    private static String payload(JsonNode value) {
        checkPayload(value, 0);
        String document = value.toString();
        if (document.getBytes(UTF_8).length > MAX_PAYLOAD_BYTES) throw invalidPayload();
        return document;
    }

    private static void checkPayload(JsonNode value, int depth) {
        if (value == null || value.isMissingNode() || depth > 64 || value.isPojo() || value.isBinary()
                || value.isFloat() && !Float.isFinite(value.floatValue())
                || value.isDouble() && !Double.isFinite(value.doubleValue())) throw invalidPayload();
        if (value.isTextual()) {
            String text = value.textValue();
            String lowerCase = text.toLowerCase(Locale.ROOT);
            if (text.indexOf(0) >= 0 || lowerCase.contains("vault:") || lowerCase.contains("env:agent_secret_")
                    || lowerCase.contains("private key-----") || lowerCase.contains("authorization:")
                    || lowerCase.contains("x-agent-tool-grants:") || lowerCase.startsWith("bearer ")
                    || lowerCase.startsWith("basic ")) throw invalidPayload();
        }
        for (var field : value.properties()) {
            String key = field.getKey();
            String normalized = key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
            if (key.indexOf(0) >= 0 || AUTH_FIELDS.contains(normalized)) throw invalidPayload();
        }
        for (var entry : value) checkPayload(entry, depth + 1);
    }

    private static void requireStep(String stepId, String inputDigest) {
        if (stepId == null || !stepId.matches(IDENTITY)) {
            throw rejected("FULL_CHECKPOINT_INVALID", "A checkpoint requires a stable step identifier");
        }
        requireDigest(inputDigest);
    }

    private static void requireDigest(String digest) {
        if (digest == null || !digest.matches(DIGEST)) {
            throw rejected("FULL_TASK_DIGEST_INVALID", "A task digest must use the canonical SHA-256 format");
        }
    }

    private static void requireIdentity(String identity) {
        if (identity == null || !identity.matches(IDENTITY)) {
            throw rejected("FULL_TASK_IDENTITY_INVALID", "A local worker or operator identifier is required");
        }
    }

    private static String randomId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static InstallRejected invalidPayload() {
        return rejected("FULL_TASK_PAYLOAD_INVALID", "Persist only bounded task data without credentials or host grants");
    }

    private static InstallRejected lostLease() {
        return rejected("FULL_TASK_LEASE_LOST", "The worker no longer owns the current task lease");
    }

    private static InstallRejected checkpointConflict() {
        return rejected("FULL_CHECKPOINT_CONFLICT", "The checkpoint already binds different inputs, action or output");
    }

    private static InstallRejected invalidPermit() {
        return rejected("FULL_WRITE_PERMIT_INVALID", "The write permit does not authorize this dispatch");
    }

    private static InstallRejected unknownOutcome() {
        return rejected("WRITE_OUTCOME_UNKNOWN", "The prior write must be reconciled before another dispatch");
    }

    private static InstallRejected reviewUnavailable() {
        return rejected("FULL_WRITE_REVIEW_UNAVAILABLE", "No unresolved write matches this task authority and dispatch");
    }

    private static InstallRejected noAuthorizationWait() {
        return rejected("FULL_TASK_AUTHORIZATION_UNAVAILABLE", "This task is not waiting for renewed authorization");
    }

    private static InstallRejected rejected(String code, String message) {
        return new InstallRejected(code, message);
    }
}
