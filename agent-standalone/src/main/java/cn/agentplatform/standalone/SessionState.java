package cn.agentplatform.standalone;

import cn.agentplatform.bundle.BundleVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class SessionState {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OWNED_TASKS = """
            FROM runtime_task q JOIN runtime_session s USING(session_id)
            JOIN runtime_turn t ON q.run_id=t.run_id AND q.session_id=t.session_id
            WHERE q.tenant=? AND q.app_code=? AND q.user_key=? AND s.expires_at>?
              AND q.tenant=s.tenant AND q.app_code=s.app_code AND q.user_key=s.user_key
            """;
    private final Path database;
    private final String tenant;
    private final BundleVerifier.AppInfo app;
    private final String releaseId;
    private final Clock clock;

    record Turn(String runId, int turnNo, String status, boolean fresh) {}
    record Event(long seq, String type, String occurredAt, JsonNode data) {}
    record Task(String id, String sessionId, Turn turn, String goal, long createdAt, String failure) {}
    record Session(String sessionId, String appCode, int versionNo, String appName, String releaseId,
                   String createdAt, long eventWatermark, List<Map<String, Object>> turns,
                   List<Map<String, Object>> messages) {}

    @FunctionalInterface
    private interface Work<T> {
        T perform(Connection connection) throws SQLException;
    }

    SessionState(Path database, String tenant, BundleVerifier.AppInfo app, String releaseId, Clock clock)
            throws SQLException {
        this.database = database;
        this.tenant = tenant;
        this.app = app;
        this.releaseId = releaseId;
        this.clock = clock;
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
                          request_id TEXT NOT NULL, goal TEXT NOT NULL,
                          UNIQUE (tenant, app_code, user_key, request_id)
                        )
                        """);
            }
            return null;
        });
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
        try (var connection = open()) {
            connection.setAutoCommit(false);
            long created = owned(connection, id, user, false);
            var turns = new ArrayList<Map<String, Object>>();
            try (var query = connection.prepareStatement("""
                    SELECT run_id, turn_no, status FROM runtime_turn WHERE session_id=? ORDER BY turn_no
                    """)) {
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
            try (var query = connection.prepareStatement("""
                    SELECT run_id, turn_no, status, input FROM runtime_turn WHERE session_id=? AND request_id=?
                    """)) {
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
                    SELECT COALESCE(MAX(turn_no),0)+1, COALESCE(SUM(status='RUNNING'),0)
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
                """)) {
            query.setString(1, tenant);
            query.setString(2, app.code());
            try (var rows = query.executeQuery()) {
                if (!rows.next() || rows.getLong(1) >= app.maxConcurrent()) {
                    throw new RequestRejected(429, "SESSION_LIMIT_REACHED", "The active-turn limit has been reached");
                }
            }
        }
        String run = identifier("r_");
        try (var insert = connection.prepareStatement("""
                INSERT INTO runtime_turn(run_id,session_id,turn_no,request_id,input,status,model_id,model_config_digest)
                VALUES (?,?,?,?,?,'RUNNING',?,?)
                """)) {
            insert.setString(1, run);
            insert.setString(2, id);
            insert.setInt(3, number);
            insert.setString(4, requestId);
            insert.setString(5, input);
            insert.setString(6, modelId);
            insert.setString(7, modelDigest);
            insert.executeUpdate();
        }
        append(connection, id, "turn/start", Map.of("turn", number, "runId", run));
        append(connection, id, "user/message", Map.of("text", input, "turn", number));
        return new Turn(run, number, "RUNNING", true);
    }

    Task submitTask(String user, String requestId, String goal, String input, String modelId, String modelDigest)
            throws SQLException {
        return write(connection -> {
            try (var known = taskQuery(connection,
                    "SELECT q.task_id,q.session_id,q.goal,s.created_at,s.expires_at,t.run_id,t.status,t.code,t.input "
                    + OWNED_TASKS + " AND q.request_id=?", user)) {
                known.setLong(4, Long.MIN_VALUE);
                known.setString(5, requestId);
                try (var row = known.executeQuery()) {
                    if (row.next()) {
                        if (row.getLong("expires_at") <= clock.millis()) {
                            throw new RequestRejected(409, "TASK_REQUEST_EXPIRED", "This task request ID has expired");
                        }
                        if (!goal.equals(row.getString("goal")) || !input.equals(row.getString("input"))) {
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
            String task = "task-" + identifier("").substring(0, 20);
            try (var insert = connection.prepareStatement("""
                    INSERT INTO runtime_task(task_id,session_id,run_id,tenant,app_code,user_key,request_id,goal)
                    VALUES(?,?,?,?,?,?,?,?)
                    """)) {
                insert.setString(1, task);
                insert.setString(2, session);
                insert.setString(3, turn.runId());
                insert.setString(4, tenant);
                insert.setString(5, app.code());
                insert.setString(6, user);
                insert.setString(7, requestId);
                insert.setString(8, goal);
                insert.executeUpdate();
            }
            return new Task(task, session, turn, goal, now.toEpochMilli(), null);
        });
    }

    Task task(String id, String user) throws SQLException {
        try (var connection = open()) {
            return ownTask(connection, id, user);
        }
    }

    Map<String, Object> listTasks(String user, String state, int page, int pageSize) throws SQLException {
        try (var connection = open()) {
            connection.setAutoCommit(false);
            String filtered = OWNED_TASKS + " AND (? IS NULL OR t.status=?)";
            long total;
            try (var count = taskQuery(connection, "SELECT count(*) " + filtered, user)) {
                count.setString(5, state);
                count.setString(6, state);
                try (var result = count.executeQuery()) {
                    if (!result.next()) throw new SQLException("Cannot count task state");
                    total = result.getLong(1);
                }
            }
            try (var query = taskQuery(connection, "SELECT q.task_id,q.session_id,q.goal,s.created_at,t.run_id,t.status,t.code "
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
        view.put("releaseId", releaseId);
        view.put("runId", task.turn().runId());
        view.put("state", task.turn().status());
        view.put("mode", "AGENT");
        view.put("purpose", "EXECUTE");
        view.put("goal", task.goal());
        view.put("createdAt", Instant.ofEpochMilli(task.createdAt()).toString());
        view.put("availableActions", List.of());
        if (task.failure() != null) view.put("reason", task.failure());
        return view;
    }

    Map<String, Object> taskResult(String id, String user) throws SQLException {
        try (var connection = open()) {
            connection.setAutoCommit(false);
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
                            result.put("result", JSON.createObjectNode().set("text", payload(row.getString(1)).get("text")));
                        }
                    }
                }
            }
            return result;
        }
    }

    List<Event> taskEvents(String id, String user, long after, int limit) throws SQLException {
        try (var connection = open()) {
            connection.setAutoCommit(false);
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
            default -> throw new IllegalStateException("Unexpected event in a task session");
        };
        if (type.startsWith("STEP_")) data.put("stepId", "entry");
        if ("TASK_FINISHED".equals(type)) data.put("state", task.turn().status());
        return new Event(event.seq(), type, event.occurredAt(), data);
    }

    private Task ownTask(Connection connection, String id, String user) throws SQLException {
        try (var statement = taskQuery(connection, "SELECT q.task_id,q.session_id,q.goal,s.created_at,t.run_id,t.status,t.code "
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

    private static Task task(ResultSet row) throws SQLException {
        return new Task(row.getString("task_id"), row.getString("session_id"),
                new Turn(row.getString("run_id"), 1, row.getString("status"), false),
                row.getString("goal"), row.getLong("created_at"), row.getString("code"));
    }

    void finish(String id, String user, Turn turn, String output, String failure) throws SQLException {
        write(connection -> {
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
            return null;
        });
    }

    Map<String, Object> run(String run, String user) throws SQLException {
        try (var connection = open(); var query = connection.prepareStatement("""
                SELECT t.session_id, t.status, t.turn_no, t.code, t.model_id, t.model_config_digest
                FROM runtime_turn t JOIN runtime_session s ON s.session_id=t.session_id
                WHERE t.run_id=? AND s.tenant=? AND s.app_code=? AND s.user_key=? AND s.expires_at>?
                """)) {
            query.setString(1, run);
            query.setString(2, tenant);
            query.setString(3, app.code());
            query.setString(4, user);
            query.setLong(5, clock.millis());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw notFound();
                var view = JSON.createObjectNode().put("runId", run).put("sessionId", rows.getString(1))
                        .put("status", rows.getString(2)).put("turnNo", rows.getInt(3)).put("releaseId", releaseId)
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

    private synchronized <T> T write(Work<T> work) throws SQLException {
        try (var connection = open()) {
            connection.setAutoCommit(false);
            try {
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
