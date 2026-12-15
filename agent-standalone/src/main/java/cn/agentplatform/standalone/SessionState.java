package cn.agentplatform.standalone;

import cn.agentplatform.bundle.BundleVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class SessionState {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration PLAN_VALIDITY = Duration.ofMinutes(15);
    private static final String VISIBLE_TASK_STATE = """
            CASE WHEN t.status='RUNNING' AND EXISTS (
                SELECT 1 FROM runtime_plan p WHERE p.run_id=t.run_id AND p.state='PENDING'
            ) THEN 'PLAN_READY' ELSE t.status END
            """;
    private static final String TASK_FIELDS =
            "SELECT q.task_id,q.session_id,q.goal,q.mode,s.created_at,t.release_id,t.run_id,t.code," + VISIBLE_TASK_STATE + " AS status ";
    private static final String OWNED_TASKS = """
            FROM runtime_task q JOIN runtime_session s USING(session_id)
            JOIN runtime_turn t ON q.run_id=t.run_id AND q.session_id=t.session_id
            WHERE q.tenant=? AND q.app_code=? AND q.user_key=? AND s.expires_at>?
              AND q.tenant=s.tenant AND q.app_code=s.app_code AND q.user_key=s.user_key
            """;
    private final Path database;
    private final FullPostgres postgres;
    private final FullTaskJournal taskJournal;
    private final String tenant;
    private final BundleVerifier.AppInfo app;
    private final String releaseId;
    private final String releaseContentDigest;
    private final Clock clock;

    record Turn(String runId, int turnNo, String status, boolean fresh) {}
    record Event(long seq, String type, String occurredAt, JsonNode data) {}
    record Task(String id, String sessionId, Turn turn, String goal, long createdAt, String failure, String mode,
                String releaseId) {}
    record RunPlan(Turn turn, String sessionId, String requestId, String releaseId, String digest, String state,
                   long expiresAt, JsonNode proposal) {}
    record Session(String sessionId, String appCode, int versionNo, String appName, String releaseId,
                   String createdAt, long eventWatermark, List<Map<String, Object>> turns,
                   List<Map<String, Object>> messages) {}

    @FunctionalInterface
    private interface Work<T> {
        T perform(Connection connection) throws SQLException;
    }

    SessionState(Path database, String tenant, BundleVerifier.AppInfo app, String releaseId, Clock clock)
            throws SQLException {
        this(database, tenant, app, releaseId, null, clock);
    }

    SessionState(Path database, String tenant, BundleVerifier.AppInfo app, String releaseId, String releaseContentDigest,
                 Clock clock) throws SQLException {
        this(database, null, tenant, app, releaseId, releaseContentDigest, clock);
        initializeSqlite();
    }

    SessionState(FullPostgres postgres, RuntimeInstaller.Installation candidate, BundleVerifier.AppInfo app, Clock clock) {
        this(null, postgres, candidate.tenant(), app, candidate.releaseId(), candidate.contentDigest(), clock);
        if (!"full".equals(candidate.profile()) || !candidate.appCode().equals(app.code())) {
            throw new InstallRejected("FULL_STATE_BINDING_MISMATCH", "Session state must match the verified full application");
        }
    }

    private SessionState(Path database, FullPostgres postgres, String tenant, BundleVerifier.AppInfo app,
            String releaseId, String releaseContentDigest, Clock clock) {
        this.database = database;
        this.postgres = postgres;
        this.taskJournal = postgres == null ? null : new FullTaskJournal(postgres::open);
        this.tenant = tenant;
        this.app = app;
        this.releaseId = releaseId;
        this.releaseContentDigest = releaseContentDigest;
        this.clock = clock;
    }

    private void initializeSqlite() throws SQLException {
        write(connection -> {
            try (var sql = connection.createStatement()) {
                sql.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS runtime_session (
                          session_id TEXT PRIMARY KEY,
                          tenant TEXT NOT NULL,
                          app_code TEXT NOT NULL,
                          user_key TEXT NOT NULL,
                          created_at INTEGER NOT NULL,
                          expires_at INTEGER NOT NULL,
                          UNIQUE (tenant, app_code, user_key, session_id)
                        )
                        """);
                sql.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS runtime_turn (
                          run_id TEXT PRIMARY KEY,
                          session_id TEXT NOT NULL REFERENCES runtime_session(session_id) ON DELETE CASCADE,
                          turn_no INTEGER NOT NULL,
                          request_id TEXT NOT NULL,
                          input TEXT NOT NULL,
                          status TEXT NOT NULL CHECK (status IN ('RUNNING','SUCCEEDED','FAILED')),
                          code TEXT,
                          model_id TEXT NOT NULL,
                          model_config_digest TEXT NOT NULL,
                          UNIQUE (session_id, request_id),
                          UNIQUE (session_id, turn_no)
                        )
                        """);
                sql.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS runtime_event (
                          session_id TEXT NOT NULL REFERENCES runtime_session(session_id) ON DELETE CASCADE,
                          seq INTEGER NOT NULL,
                          type TEXT NOT NULL,
                          occurred_at INTEGER NOT NULL,
                          data TEXT NOT NULL,
                          PRIMARY KEY (session_id, seq)
                        )
                        """);
                sql.executeUpdate("""
                        CREATE INDEX IF NOT EXISTS runtime_session_owner
                        ON runtime_session (tenant, app_code, user_key, created_at DESC, session_id DESC)
                        """);
                sql.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS runtime_task (
                          task_id TEXT PRIMARY KEY, session_id TEXT NOT NULL UNIQUE
                            REFERENCES runtime_session(session_id) ON DELETE CASCADE,
                          run_id TEXT NOT NULL REFERENCES runtime_turn(run_id) ON DELETE CASCADE,
                          tenant TEXT NOT NULL, app_code TEXT NOT NULL, user_key TEXT NOT NULL,
                          request_id TEXT NOT NULL, goal TEXT NOT NULL, mode TEXT NOT NULL DEFAULT 'AGENT',
                          UNIQUE (tenant, app_code, user_key, request_id)
                        )
                        """);
                sql.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS runtime_plan (
                          run_id TEXT PRIMARY KEY REFERENCES runtime_turn(run_id) ON DELETE CASCADE,
                          digest TEXT NOT NULL, proposal TEXT NOT NULL, expires_at INTEGER NOT NULL,
                          state TEXT NOT NULL CHECK(state IN ('PENDING','APPROVED','DENIED','EXPIRED','INTERRUPTED'))
                        )
                        """);
            }
            ensureColumn(connection, "runtime_turn", "release_id", "TEXT");
            ensureColumn(connection, "runtime_turn", "release_content_digest", "TEXT");
            ensureColumn(connection, "runtime_task", "mode", "TEXT NOT NULL DEFAULT 'AGENT'");
            return null;
        });
    }

    String releaseId() {
        return releaseId;
    }

    private static void ensureColumn(Connection connection, String table, String name, String declaration) throws SQLException {
        try (var schema = connection.createStatement()) {
            try (var columns = schema.executeQuery("PRAGMA table_info(" + table + ")")) {
                while (columns.next()) {
                    if (name.equals(columns.getString("name"))) return;
                }
            }
            schema.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + name + " " + declaration);
        }
    }

    String create(String userKey) throws SQLException {
        return write(connection -> createSession(connection, userKey, clock.instant()));
    }

    private String createSession(Connection connection, String userKey, Instant now) throws SQLException {
        var id = identifier("s_");
        try (var insert = connection.prepareStatement("""
                INSERT INTO runtime_session(session_id, tenant, app_code, user_key, created_at, expires_at)
                VALUES (?,?,?,?,?,?)
                """)) {
            insert.setString(1, id);
            insert.setString(2, tenant);
            insert.setString(3, app.code());
            insert.setString(4, userKey);
            insert.setLong(5, now.toEpochMilli());
            insert.setLong(6, now.plus(app.ttlHours(), ChronoUnit.HOURS).toEpochMilli());
            insert.executeUpdate();
        }
        return id;
    }

    List<Map<String, Object>> list(String user, long before, int limit) throws SQLException {
        try (var connection = open(); var query = connection.prepareStatement("""
                SELECT session_id, created_at FROM runtime_session
                WHERE tenant=? AND app_code=? AND user_key=? AND expires_at>? AND created_at<?
                  AND NOT EXISTS (SELECT 1 FROM runtime_task q WHERE q.session_id=runtime_session.session_id)
                ORDER BY created_at DESC, session_id DESC LIMIT ?
                """)) {
            query.setString(1, tenant);
            query.setString(2, app.code());
            query.setString(3, user);
            query.setLong(4, clock.millis());
            query.setLong(5, before);
            query.setInt(6, limit);
            List<Map<String, Object>> views = new ArrayList<>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    views.add(Map.of("sessionId", rows.getString(1), "appCode", app.code(),
                            "versionNo", app.versionNo(), "appName", app.displayName(),
                            "lastActiveAt", Instant.ofEpochMilli(rows.getLong(2)).toString(), "state", "ACTIVE"));
                }
            }
            return List.copyOf(views);
        }
    }

    Session get(String id, String user) throws SQLException {
        try (var connection = openSnapshot()) {
            long created = owned(connection, id, user, false);
            var turns = new ArrayList<Map<String, Object>>();
            try (var query = connection.prepareStatement("""
                    SELECT t.run_id, t.turn_no, %s AS status FROM runtime_turn t WHERE session_id=? ORDER BY turn_no
                    """.formatted(VISIBLE_TASK_STATE))) {
                query.setString(1, id);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) turns.add(Map.of("runId", rows.getString(1), "turnNo", rows.getInt(2), "status", rows.getString(3)));
                }
            }
            return new Session(id, app.code(), app.versionNo(), app.displayName(), releaseId,
                    Instant.ofEpochMilli(created).toString(), watermark(connection, id), List.copyOf(turns),
                    messages(connection, id, true));
        }
    }

    Turn submit(String id, String user, String requestId, String input, String modelId, String modelDigest)
            throws SQLException {
        return write(connection -> {
            owned(connection, id, user, false);
            expirePendingPlan(connection, id, user);
            try (var query = connection.prepareStatement("""
                    SELECT t.run_id, t.turn_no, %s AS status, t.input FROM runtime_turn t WHERE session_id=? AND request_id=?
                    """.formatted(VISIBLE_TASK_STATE))) {
                query.setString(1, id);
                query.setString(2, requestId);
                try (var rows = query.executeQuery()) {
                    if (rows.next()) {
                        if (!input.equals(rows.getString("input"))) {
                            throw new RequestRejected(409, "REQUEST_REPLAY", "Request ID is already bound to different inputs");
                        }
                        return new Turn(rows.getString("run_id"), rows.getInt("turn_no"), rows.getString("status"), false);
                    }
                }
            }

            int number;
            try (var query = connection.prepareStatement("""
                    SELECT COALESCE(MAX(turn_no),0)+1, COALESCE(SUM(CASE WHEN status='RUNNING' THEN 1 ELSE 0 END),0)
                    FROM runtime_turn WHERE session_id=?
                    """)) {
                query.setString(1, id);
                try (var rows = query.executeQuery()) {
                    rows.next();
                    number = rows.getInt(1);
                    if (rows.getInt(2) > 0) {
                        throw new RequestRejected(409, "TURN_IN_PROGRESS", "The current turn still owns the session");
                    }
                }
            }
            return createTurn(connection, id, number, requestId, input, modelId, modelDigest);
        });
    }

    private Turn createTurn(Connection connection, String id, int number, String requestId, String input,
                            String modelId, String modelDigest) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT count(*) FROM runtime_turn t JOIN runtime_session s ON s.session_id=t.session_id
                WHERE s.tenant=? AND s.app_code=? AND t.status='RUNNING'
                  AND NOT EXISTS (SELECT 1 FROM runtime_plan p WHERE p.run_id=t.run_id AND p.state='PENDING' AND p.expires_at<=?)
                """)) {
            query.setString(1, tenant);
            query.setString(2, app.code());
            query.setLong(3, clock.millis());
            try (var rows = query.executeQuery()) {
                if (!rows.next() || rows.getLong(1) >= app.maxConcurrent()) {
                    throw new RequestRejected(429, "SESSION_LIMIT_REACHED", "The active-turn limit has been reached");
                }
            }
        }
        String run = identifier("r_");
        try (var insert = connection.prepareStatement("""
                INSERT INTO runtime_turn(run_id,session_id,turn_no,request_id,input,status,model_id,model_config_digest,
                   release_id,release_content_digest)
                VALUES (?,?,?,?,?,'RUNNING',?,?,?,?)
                """)) {
            insert.setString(1, run);
            insert.setString(2, id);
            insert.setInt(3, number);
            insert.setString(4, requestId);
            insert.setString(5, input);
            insert.setString(6, modelId);
            insert.setString(7, modelDigest);
            insert.setString(8, releaseContentDigest == null ? null : releaseId);
            insert.setString(9, releaseContentDigest);
            insert.executeUpdate();
        }
        append(connection, id, "turn/start", Map.of("turn", number, "runId", run));
        append(connection, id, "user/message", Map.of("text", input, "turn", number));
        return new Turn(run, number, "RUNNING", true);
    }

    Task submitTask(String user, String requestId, String goal, String input, String modelId, String modelDigest, String mode)
            throws SQLException {
        return write(connection -> {
            try (var known = taskQuery(connection,
                    TASK_FIELDS + ",s.expires_at,t.input "
                    + OWNED_TASKS + " AND q.request_id=?", user)) {
                known.setLong(4, Long.MIN_VALUE);
                known.setString(5, requestId);
                try (var row = known.executeQuery()) {
                    if (row.next()) {
                        if (row.getLong("expires_at") <= clock.millis()) {
                            throw new RequestRejected(409, "TASK_REQUEST_EXPIRED", "This task request ID has expired");
                        }
                        if (!goal.equals(row.getString("goal")) || !input.equals(row.getString("input"))
                                || !mode.equals(row.getString("mode"))) {
                            throw new RequestRejected(409, "REQUEST_REPLAY", "This task request ID has different inputs");
                        }
                        return task(row);
                    }
                }
            }
            Instant now = clock.instant();
            // Task, private session, and run commit together, so retries consult the same durable dispatch fact.
            String session = createSession(connection, user, now);
            Turn turn = createTurn(connection, session, 1, requestId, input, modelId, modelDigest);
            String task = taskJournal == null ? "task-" + identifier("").substring(0, 20)
                    : registerFullTask(connection, user, requestId, goal, mode, turn);
            try (var insert = connection.prepareStatement("""
                    INSERT INTO runtime_task(task_id,session_id,run_id,tenant,app_code,user_key,request_id,goal,mode)
                    VALUES(?,?,?,?,?,?,?,?,?)
                    """)) {
                insert.setString(1, task);
                insert.setString(2, session);
                insert.setString(3, turn.runId());
                insert.setString(4, tenant);
                insert.setString(5, app.code());
                insert.setString(6, user);
                insert.setString(7, requestId);
                insert.setString(8, goal);
                insert.setString(9, mode);
                insert.executeUpdate();
            }
            return new Task(task, session, turn, goal, now.toEpochMilli(), null, mode, releaseId);
        });
    }

    private String registerFullTask(Connection connection, String user, String requestId, String goal, String mode,
            Turn turn) throws SQLException {
        var scope = new FullTaskJournal.TaskScope(releaseId, user, requestId);
        // The scoped runtime turn is the input authority. The queue needs only its binding, not another copy of the input.
        var input = new FullTaskJournal.TaskInput(mode, goal, JSON.createObjectNode().put("runId", turn.runId()));
        return taskJournal.submit(connection, scope, input).id();
    }

    Task task(String id, String user) throws SQLException {
        try (var connection = open()) {
            return ownTask(connection, id, user);
        }
    }

    Map<String, Object> listTasks(String user, String state, int page, int pageSize) throws SQLException {
        try (var connection = openSnapshot()) {
            String filtered = OWNED_TASKS + " AND (? IS NULL OR (" + VISIBLE_TASK_STATE + ")=?)";
            long total;
            try (var count = taskQuery(connection, "SELECT count(*) " + filtered, user)) {
                count.setString(5, state);
                count.setString(6, state);
                try (var result = count.executeQuery()) {
                    if (!result.next()) throw new SQLException("Cannot count task state");
                    total = result.getLong(1);
                }
            }
            try (var query = taskQuery(connection, TASK_FIELDS
                    + filtered + " ORDER BY s.created_at DESC,q.task_id DESC LIMIT ? OFFSET ?", user)) {
                query.setString(5, state);
                query.setString(6, state);
                query.setInt(7, pageSize);
                query.setLong(8, (long) (page - 1) * pageSize);
                var items = new ArrayList<Map<String, Object>>();
                try (var result = query.executeQuery()) {
                    while (result.next()) items.add(taskView(task(result)));
                }
                return Map.of("page", page, "pageSize", pageSize, "total", total, "tasks", List.copyOf(items));
            }
        }
    }

    Map<String, Object> taskView(Task task) {
        var view = new LinkedHashMap<String, Object>();
        view.put("taskId", task.id());
        view.put("appCode", app.code());
        view.put("releaseId", task.releaseId());
        view.put("runId", task.turn().runId());
        view.put("state", task.turn().status());
        view.put("mode", task.mode());
        view.put("purpose", "PLAN".equals(task.mode()) ? "PLAN" : "EXECUTE");
        view.put("goal", task.goal());
        view.put("createdAt", Instant.ofEpochMilli(task.createdAt()).toString());
        view.put("availableActions", List.of());
        if (task.failure() != null) view.put("reason", task.failure());
        return view;
    }

    Map<String, Object> taskResult(String id, String user) throws SQLException {
        try (var connection = openSnapshot()) {
            var task = ownTask(connection, id, user);
            var result = new LinkedHashMap<String, Object>();
            result.put("taskId", id);
            result.put("state", task.turn().status());
            result.put("result", null);
            result.put("resultSummary", task.goal().substring(0, Math.min(task.goal().length(), 200)));
            result.put("artifacts", List.of());
            if (task.failure() != null) result.put("reason", task.failure());
            if ("SUCCEEDED".equals(task.turn().status())) {
                try (var query = connection.prepareStatement("""
                        SELECT data FROM runtime_event WHERE session_id=? AND type='assistant/message' ORDER BY seq LIMIT 1
                        """)) {
                    query.setString(1, task.sessionId());
                    try (var row = query.executeQuery()) {
                        if (row.next()) {
                            var text = payload(row.getString(1)).path("text");
                            result.put("result", "FLOW".equals(app.type()) ? payload(text.asText())
                                    : JSON.createObjectNode().set("text", text));
                        }
                    }
                }
            }
            return result;
        }
    }

    List<Event> taskEvents(String id, String user, long after, int limit) throws SQLException {
        try (var connection = openSnapshot()) {
            var task = ownTask(connection, id, user);
            return events(connection, task.sessionId(), after, limit).stream().map(event -> taskEvent(task, event)).toList();
        }
    }

    private static Event taskEvent(Task task, Event event) {
        var data = JSON.createObjectNode().put("taskId", task.id()).put("runId", task.turn().runId());
        String type = switch (event.type()) {
            case "turn/start" -> "TASK_ACCEPTED";
            case "user/message" -> "STEP_STARTED";
            case "assistant/message" -> "STEP_FINISHED";
            case "turn/end" -> "TASK_FINISHED";
            case "plan/ready" -> "PLAN_VALIDATED";
            default -> event.type();
        };
        if (event.type().startsWith("plan/") || event.type().startsWith("tool/") || event.type().startsWith("flow/")) {
            data.setAll((ObjectNode) event.data());
        }
        if (type.startsWith("STEP_")) data.put("stepId", "entry");
        if ("TASK_FINISHED".equals(type)) data.put("state", task.turn().status());
        return new Event(event.seq(), type, event.occurredAt(), data);
    }

    private Task ownTask(Connection connection, String id, String user) throws SQLException {
        try (var statement = taskQuery(connection, TASK_FIELDS
                + OWNED_TASKS + " AND q.task_id=?", user)) {
            statement.setString(5, id);
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw notFound();
                return task(result);
            }
        }
    }

    private PreparedStatement taskQuery(Connection connection, String query, String user) throws SQLException {
        var statement = connection.prepareStatement(query);
        statement.setString(1, tenant);
        statement.setString(2, app.code());
        statement.setString(3, user);
        statement.setLong(4, clock.millis());
        return statement;
    }

    private Task task(ResultSet row) throws SQLException {
        String source = row.getString("release_id");
        return new Task(row.getString("task_id"), row.getString("session_id"),
                new Turn(row.getString("run_id"), 1, row.getString("status"), false),
                row.getString("goal"), row.getLong("created_at"), row.getString("code"), row.getString("mode"),
                source == null ? releaseId : source);
    }

    RunPlan propose(String session, String user, Turn turn, JsonNode proposal) throws SQLException {
        return propose(session, user, turn, proposal, null, false);
    }

    RunPlan propose(String session, String user, Turn turn, JsonNode proposal, FullTaskJournal.Lease lease,
            boolean waitForDecision) throws SQLException {
        return write(connection -> {
            if (lease != null) FullTaskJournal.lockLease(connection, lease);
            requireRunning(connection, session, user, turn.runId());
            String digest = ConfirmedWrites.argumentsDigest(proposal);
            long expiresAt = clock.instant().plus(PLAN_VALIDITY).toEpochMilli();
            try (var insert = connection.prepareStatement("""
                    INSERT INTO runtime_plan(run_id,digest,proposal,expires_at,state) VALUES(?,?,?,?,'PENDING')
                    """)) {
                insert.setString(1, turn.runId());
                insert.setString(2, digest);
                insert.setString(3, proposal.toString());
                insert.setLong(4, expiresAt);
                insert.executeUpdate();
            }
            append(connection, session, "plan/ready", Map.of("runId", turn.runId(), "turn", turn.turnNo(),
                    "planDigest", digest, "expiresAt", Instant.ofEpochMilli(expiresAt).toString()));
            if (lease != null && waitForDecision) taskJournal.awaitAuthorization(connection, lease);
            return plan(connection, turn.runId(), user);
        });
    }

    RunPlan plan(String runId, String user) throws SQLException {
        try (var connection = open()) {
            return plan(connection, runId, user);
        }
    }

    private RunPlan plan(Connection connection, String runId, String user) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT t.run_id,t.turn_no,t.status,t.request_id,t.release_id,t.session_id,p.digest,p.proposal,p.expires_at,p.state
                FROM runtime_plan p JOIN runtime_turn t USING(run_id) JOIN runtime_session s ON s.session_id=t.session_id
                WHERE t.run_id=? AND s.tenant=? AND s.app_code=? AND s.user_key=? AND s.expires_at>?
                """)) {
            query.setString(1, runId);
            query.setString(2, tenant);
            query.setString(3, app.code());
            query.setString(4, user);
            query.setLong(5, clock.millis());
            try (var row = query.executeQuery()) {
                if (!row.next()) throw notFound();
                var proposal = payload(row.getString("proposal"));
                String digest = row.getString("digest");
                if (!digest.equals(ConfirmedWrites.argumentsDigest(proposal))) {
                    throw new SQLException("Persisted plan content no longer matches its digest");
                }
                String source = row.getString("release_id");
                return new RunPlan(new Turn(runId, row.getInt("turn_no"), row.getString("status"), false),
                        row.getString("session_id"), row.getString("request_id"), source == null ? releaseId : source,
                        digest, row.getString("state"), row.getLong("expires_at"), proposal);
            }
        }
    }

    RunPlan decidePlan(String runId, String user, String reviewedDigest, boolean approve, boolean automatic)
            throws SQLException {
        return decidePlan(runId, user, reviewedDigest, approve, automatic, null);
    }

    RunPlan decidePlan(String runId, String user, String reviewedDigest, boolean approve, boolean automatic,
            FullTaskJournal.Lease lease) throws SQLException {
        return write(connection -> {
            if (lease != null) FullTaskJournal.lockLease(connection, lease);
            var planned = plan(connection, runId, user);
            if (!planned.digest().equals(reviewedDigest)) {
                throw new RequestRejected(409, "PLAN_DIGEST_MISMATCH", "The decision must match the reviewed plan");
            }
            String decision = approve ? "APPROVED" : "DENIED";
            if (decision.equals(planned.state())) return planned;
            if (!"PENDING".equals(planned.state()) || !"RUNNING".equals(planned.turn().status())) {
                throw new RequestRejected(409, "PLAN_STATE_CONFLICT", "The plan is no longer awaiting a decision");
            }
            if (clock.millis() >= planned.expiresAt()) {
                setPlanState(connection, runId, "EXPIRED");
                settleDeclinedPlan(connection, planned, user, "PLAN_EXPIRED");
                complete(connection, planned.sessionId(), user, planned.turn(), "", "PLAN_EXPIRED");
                return plan(connection, runId, user);
            }
            setPlanState(connection, runId, decision);
            append(connection, planned.sessionId(), approve ? "plan/approved" : "plan/denied",
                    Map.of("runId", runId, "turn", planned.turn().turnNo(), "planDigest", reviewedDigest,
                            "automatic", automatic));
            if (!approve) {
                settleDeclinedPlan(connection, planned, user, "PLAN_REJECTED");
                complete(connection, planned.sessionId(), user, planned.turn(), "", "PLAN_REJECTED");
                return plan(connection, runId, user);
            }
            return new RunPlan(new Turn(runId, planned.turn().turnNo(), "RUNNING", true), planned.sessionId(),
                    planned.requestId(), planned.releaseId(), planned.digest(), decision, planned.expiresAt(), planned.proposal());
        });
    }

    private void settleDeclinedPlan(Connection connection, RunPlan plan, String user, String code) throws SQLException {
        if (taskJournal != null) {
            taskJournal.declinePlan(connection, new FullTaskJournal.TaskScope(plan.releaseId(), user, plan.requestId()),
                    plan.turn().runId(), code);
        }
    }

    private static void setPlanState(Connection connection, String runId, String state) throws SQLException {
        try (var update = connection.prepareStatement("UPDATE runtime_plan SET state=? WHERE run_id=? AND state='PENDING'")) {
            update.setString(1, state);
            update.setString(2, runId);
            if (update.executeUpdate() != 1) {
                throw new RequestRejected(409, "PLAN_STATE_CONFLICT", "The plan is no longer awaiting a decision");
            }
        }
    }

    private void expirePendingPlan(Connection connection, String session, String user) throws SQLException {
        Turn expired = null;
        try (var query = connection.prepareStatement("""
                SELECT t.run_id,t.turn_no FROM runtime_turn t JOIN runtime_plan p USING(run_id)
                WHERE t.session_id=? AND t.status='RUNNING' AND p.state='PENDING' AND p.expires_at<=?
                """)) {
            query.setString(1, session);
            query.setLong(2, clock.millis());
            try (var row = query.executeQuery()) {
                if (row.next()) expired = new Turn(row.getString(1), row.getInt(2), "RUNNING", false);
            }
        }
        if (expired != null) {
            setPlanState(connection, expired.runId(), "EXPIRED");
            complete(connection, session, user, expired, "", "PLAN_EXPIRED");
        }
    }

    void executionEvent(String session, String user, Turn turn, String type, Map<String, Object> fields)
            throws SQLException {
        executionEvent(session, user, turn, type, fields, null);
    }

    void executionEvent(String session, String user, Turn turn, String type, Map<String, Object> fields,
            FullTaskJournal.Lease lease) throws SQLException {
        write(connection -> {
            if (lease != null) FullTaskJournal.lockLease(connection, lease);
            requireRunning(connection, session, user, turn.runId());
            var data = new LinkedHashMap<>(fields);
            data.put("turn", turn.turnNo());
            data.put("runId", turn.runId());
            append(connection, session, type, data);
            return null;
        });
    }

    private void requireRunning(Connection connection, String session, String user, String runId) throws SQLException {
        owned(connection, session, user, true);
        try (var query = connection.prepareStatement("""
                SELECT 1 FROM runtime_turn WHERE run_id=? AND session_id=? AND status='RUNNING'
                """)) {
            query.setString(1, runId);
            query.setString(2, session);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw notFound();
            }
        }
    }

    void finish(String id, String user, Turn turn, String output, String failure) throws SQLException {
        write(connection -> {
            complete(connection, id, user, turn, output, failure);
            return null;
        });
    }

    boolean finishFullTask(FullTaskJournal.Lease lease, String output, String failure) throws SQLException {
        if (taskJournal == null) throw new IllegalStateException("A full task lease requires PostgreSQL session state");
        return write(connection -> {
            var scope = lease.task().scope();
            var task = ownTask(connection, lease.task().id(), scope.userKey());
            if (!releaseId.equals(scope.releaseId()) || !releaseId.equals(task.releaseId())
                    || !task.turn().runId().equals(lease.task().input().inputs().path("runId").textValue())) {
                throw new InstallRejected("FULL_TASK_SCOPE_INVALID", "The lease does not own this runtime task");
            }
            if (failure == null) {
                taskJournal.finish(connection, lease, JSON.createObjectNode().put("runId", task.turn().runId()));
            } else if (taskJournal.fail(connection, lease, failure) == FullTaskJournal.State.AWAITING_RECONCILIATION) {
                return false;
            }
            // Queue settlement, run output and the terminal events are visible after the same commit.
            complete(connection, task.sessionId(), scope.userKey(), task.turn(), output, failure);
            return true;
        });
    }

    private void complete(Connection connection, String id, String user, Turn turn, String output, String failure)
            throws SQLException {
        try (var update = connection.prepareStatement("""
                    UPDATE runtime_turn SET status=?, code=?
                    WHERE run_id=? AND status='RUNNING' AND session_id=(
                        SELECT session_id FROM runtime_session WHERE tenant=? AND app_code=? AND user_key=? AND session_id=?
                    )
                    """)) {
                update.setString(1, failure == null ? "SUCCEEDED" : "FAILED");
                update.setString(2, failure);
                update.setString(3, turn.runId());
                update.setString(4, tenant);
                update.setString(5, app.code());
                update.setString(6, user);
                update.setString(7, id);
                if (update.executeUpdate() != 1) throw notFound();
        }
        if (failure == null) append(connection, id, "assistant/message", Map.of("text", output, "turn", turn.turnNo()));
        var event = failure == null
                ? Map.of("turn", turn.turnNo(), "reason", "completed")
                : Map.of("turn", turn.turnNo(), "reason", "interrupted", "code", failure);
        append(connection, id, "turn/end", event);
    }

    Map<String, Object> run(String run, String user) throws SQLException {
        try (var connection = open(); var query = connection.prepareStatement("""
                SELECT t.session_id, %s AS status, t.turn_no, t.code, t.model_id, t.model_config_digest, t.release_id
                FROM runtime_turn t JOIN runtime_session s ON s.session_id=t.session_id
                WHERE t.run_id=? AND s.tenant=? AND s.app_code=? AND s.user_key=? AND s.expires_at>?
                """.formatted(VISIBLE_TASK_STATE))) {
            query.setString(1, run);
            query.setString(2, tenant);
            query.setString(3, app.code());
            query.setString(4, user);
            query.setLong(5, clock.millis());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw notFound();
                String source = rows.getString(7);
                var view = JSON.createObjectNode().put("runId", run).put("sessionId", rows.getString(1))
                        .put("status", rows.getString(2)).put("turnNo", rows.getInt(3))
                        .put("releaseId", source == null ? releaseId : source)
                        .put("modelConnectionId", rows.getString(5)).put("modelConfigDigest", rows.getString(6));
                if (rows.getString(4) != null) view.put("code", rows.getString(4));
                return Map.of("run", view);
            }
        }
    }

    List<Map<String, Object>> history(String id, String user) throws SQLException {
        try (var connection = open()) {
            owned(connection, id, user, true);
            return messages(connection, id, false);
        }
    }

    List<Event> events(String id, String user, long after, int limit) throws SQLException {
        try (var connection = open()) {
            owned(connection, id, user, false);
            return events(connection, id, after, limit);
        }
    }

    private static List<Event> events(Connection connection, String id, long after, int limit) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT seq,type,occurred_at,data FROM runtime_event
                WHERE session_id=? AND seq>? ORDER BY seq LIMIT ?
                """)) {
            statement.setString(1, id);
            statement.setLong(2, after);
            statement.setInt(3, limit);
            List<Event> found = new ArrayList<>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) found.add(new Event(rows.getLong(1), rows.getString(2),
                        Instant.ofEpochMilli(rows.getLong(3)).toString(), payload(rows.getString(4))));
            }
            return List.copyOf(found);
        }
    }

    void recoverInterrupted() throws SQLException {
        if (postgres != null) {
            throw new InstallRejected("FULL_RECOVERY_REQUIRES_LEASES", "Full recovery requires the owner and lease generation");
        }
        write(connection -> {
            record Pending(String run, String session, int turn) {}
            var pending = new ArrayList<Pending>();
            try (var query = connection.prepareStatement("""
                    SELECT t.run_id, t.session_id, t.turn_no FROM runtime_turn t
                    JOIN runtime_session s ON t.session_id=s.session_id
                    WHERE s.tenant=? AND s.app_code=? AND t.status='RUNNING'
                    """)) {
                query.setString(1, tenant);
                query.setString(2, app.code());
                try (var rows = query.executeQuery()) {
                    while (rows.next()) pending.add(new Pending(rows.getString(1), rows.getString(2), rows.getInt(3)));
                }
            }
            try (var update = connection.prepareStatement("""
                    UPDATE runtime_turn SET status='FAILED',code='RUNTIME_INTERRUPTED'
                    WHERE run_id=? AND status='RUNNING'
                    """)) {
                for (var turn : pending) {
                    update.setString(1, turn.run());
                    update.executeUpdate();
                    try (var changed = connection.prepareStatement("""
                            UPDATE runtime_plan SET state='INTERRUPTED' WHERE run_id=? AND state='PENDING'
                            """)) {
                        changed.setString(1, turn.run());
                        changed.executeUpdate();
                    }
                    append(connection, turn.session(), "turn/end",
                            Map.of("turn", turn.turn(), "reason", "interrupted", "code", "RUNTIME_INTERRUPTED"));
                }
            }
            return null;
        });
    }

    private long owned(Connection connection, String id, String user, boolean allowTaskSession) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT created_at FROM runtime_session
                WHERE session_id=? AND tenant=? AND app_code=? AND user_key=? AND expires_at>?
                  AND (? OR NOT EXISTS (SELECT 1 FROM runtime_task q WHERE q.session_id=runtime_session.session_id))
                """)) {
            query.setString(1, id);
            query.setString(2, tenant);
            query.setString(3, app.code());
            query.setString(4, user);
            query.setLong(5, clock.millis());
            query.setBoolean(6, allowTaskSession);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw notFound();
                return rows.getLong(1);
            }
        }
    }

    private static List<Map<String, Object>> messages(Connection connection, String id, boolean surface)
            throws SQLException {
        var result = new ArrayList<Map<String, Object>>();
        try (var query = connection.prepareStatement("""
                SELECT seq,type,data FROM runtime_event WHERE session_id=?
                AND type IN ('user/message','assistant/message') ORDER BY seq
                """)) {
            query.setString(1, id);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    boolean assistant = "assistant/message".equals(rows.getString(2));
                    var role = assistant ? "assistant" : "user";
                    var data = payload(rows.getString(3));
                    if (surface) result.add(Map.of("seq", rows.getLong(1), "role", role, "content", data));
                    else result.add(Map.of("role", role, "content", data.path("text").asText()));
                }
            }
        }
        return List.copyOf(result);
    }

    private void append(Connection connection, String id, String type, Map<String, ?> data) throws SQLException {
        long seq = watermark(connection, id) + 1;
        try (var insert = connection.prepareStatement("""
                INSERT INTO runtime_event(session_id,seq,type,occurred_at,data) VALUES (?,?,?,?,?)
                """)) {
            insert.setString(1, id);
            insert.setLong(2, seq);
            insert.setString(3, type);
            insert.setLong(4, clock.millis());
            insert.setString(5, JSON.valueToTree(data).toString());
            insert.executeUpdate();
        }
    }

    private static long watermark(Connection connection, String id) throws SQLException {
        try (var query = connection.prepareStatement("SELECT COALESCE(MAX(seq),0) FROM runtime_event WHERE session_id=?")) {
            query.setString(1, id);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private Connection open() throws SQLException {
        if (postgres != null) return postgres.open();
        var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
        try (var config = connection.createStatement()) {
            config.execute("PRAGMA foreign_keys=ON");
            config.execute("PRAGMA busy_timeout=5000");
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
        return connection;
    }

    private Connection openSnapshot() throws SQLException {
        var connection = open();
        try {
            if (postgres != null) {
                connection.setReadOnly(true);
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            }
            connection.setAutoCommit(false);
            return connection;
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
    }

    private synchronized <T> T write(Work<T> work) throws SQLException {
        try (var connection = open()) {
            connection.setAutoCommit(false);
            try {
                if (postgres != null) lockDeployment(connection);
                T result = work.perform(connection);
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

    private void lockDeployment(Connection connection) throws SQLException {
        // Turn admission uses a deployment-wide limit, and event sequence allocation must be committed
        // with the associated state change. The transaction lock covers both decisions across instances.
        try (var lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?),hashtext(?))")) {
            lock.setString(1, tenant);
            lock.setString(2, app.code());
            lock.execute();
        }
    }

    private static String identifier(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    private static JsonNode payload(String text) throws SQLException {
        try {
            return JSON.readTree(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new SQLException("Invalid local event payload", invalid);
        }
    }

    private static RequestRejected notFound() {
        return new RequestRejected(404, "RESOURCE_NOT_FOUND", "Resource not found in this session scope");
    }
}
