package cn.agentplatform.standalone;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class DiagnosticEvidence {
    private static final Set<String> WRITE_STATES = Set.of("PENDING", "APPROVED", "DENIED", "DISPATCHED",
            "UNKNOWN", "APPLIED", "NOT_APPLIED");

    record Event(long seq, String type, long occurredAt, JsonNode data) {}
    record PrivateTool(String code, JsonNode arguments, JsonNode result) {}
    record Write(String tool, String state, String argumentsDigest, Long decidedAt, Long reconciledAt) {}
    record Run(String id, String appCode, String releaseId, String contentDigest, String profile, String status,
               String failure, String modelDigest, long recordedAt, int turn, List<Event> events,
               List<PrivateTool> privateTools, List<Write> writes, JsonNode frozen) {}

    private DiagnosticEvidence() {}

    static Run read(RuntimeInstaller.MaintenanceState state, Path runtimeRoot, String runId, int maxBytes,
                    JsonNode frozen, List<PrivateTool> privateTools) throws IOException, SQLException {
        requireId(runId);
        var installation = state.installation();
        try (var db = readOnly(state.database())) {
            db.setAutoCommit(false);
            var source = releaseColumns(db);
            String query = """
                    SELECT t.session_id,t.status,t.code,t.turn_no,t.model_config_digest
                    """ + source + """
                    FROM runtime_turn t JOIN runtime_session s ON s.session_id=t.session_id
                    WHERE t.run_id=? AND s.tenant=? AND s.app_code=?
                    """;
            try (var selected = db.prepareStatement(query)) {
                selected.setString(1, runId);
                selected.setString(2, installation.tenant());
                selected.setString(3, installation.appCode());
                try (var rows = selected.executeQuery()) {
                    if (!rows.next()) throw missing();
                    String status = safeStatus(rows.getString(2));
                    String releaseId = rows.getString(6);
                    String contentDigest = rows.getString(7);
                    validateSource(releaseId, contentDigest);
                    if (installation.releaseId().equals(releaseId) && !installation.contentDigest().equals(contentDigest)) {
                        throw new InstallRejected("DIAGNOSTIC_INSTALLATION_INVALID", "Run content does not match its installed release");
                    }
                    boolean upgraded = releaseId != null && !releaseId.equals(installation.releaseId());
                    var events = events(db, rows.getString(1), rows.getInt(4), runId, maxBytes, false);
                    long recordedAt = events.isEmpty() ? Instant.EPOCH.toEpochMilli() : events.getLast().occurredAt();
                    String activeRelease = releaseId == null ? installation.releaseId() : releaseId;
                    List<Write> recordedWrites = runtimeRoot == null ? List.of() : writes(runtimeRoot, installation,
                            runId, activeRelease);
                    // A migrated run retains its source identity. The new release policy cannot authorize old raw content.
                    JsonNode classifiers = upgraded ? blockBody() : frozen.deepCopy();
                    return new Run(runId, installation.appCode(), activeRelease,
                            contentDigest == null ? installation.contentDigest() : contentDigest,
                            installation.profile(), status, rows.getString(3), rows.getString(5), recordedAt,
                            rows.getInt(4), events, List.copyOf(privateTools), recordedWrites, classifiers);
                }
            }
        }
    }

    static Run read(FullPostgres postgres, RuntimeInstaller.Installation installation, String runId, int maxBytes,
                    JsonNode frozen, List<PrivateTool> privateTools) throws IOException, SQLException {
        requireId(runId);
        try (var db = postgres.open()) {
            db.setReadOnly(true);
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            db.setAutoCommit(false);
            try (var selected = db.prepareStatement("""
                    SELECT t.session_id,t.status,t.code,t.turn_no,t.model_config_digest,t.release_id,t.release_content_digest
                    FROM runtime_turn t JOIN runtime_session s ON s.session_id=t.session_id
                    WHERE t.run_id=? AND s.tenant=? AND s.app_code=?
                    """)) {
                selected.setString(1, runId);
                selected.setString(2, installation.tenant());
                selected.setString(3, installation.appCode());
                try (var rows = selected.executeQuery()) {
                    if (!rows.next()) throw missing();
                    String release = rows.getString(6);
                    String digest = rows.getString(7);
                    validateSource(release, digest);
                    boolean current = installation.releaseId().equals(release);
                    if (current && !installation.contentDigest().equals(digest)) {
                        throw new InstallRejected("DIAGNOSTIC_INSTALLATION_INVALID", "Run content does not match its installed release");
                    }
                    int turn = rows.getInt(4);
                    var events = events(db, rows.getString(1), turn, runId, maxBytes, true);
                    long recordedAt = events.isEmpty() ? Instant.EPOCH.toEpochMilli() : events.getLast().occurredAt();
                    return new Run(runId, installation.appCode(), release, digest, installation.profile(),
                            safeStatus(rows.getString(2)), rows.getString(3), rows.getString(5), recordedAt, turn,
                            events, List.copyOf(privateTools), fullWrites(db, runId, release),
                            current ? frozen.deepCopy() : blockBody());
                }
            }
        }
    }

    static Connection readOnly(Path database) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro");
    }

    private static String releaseColumns(Connection db) throws SQLException {
        var columns = new HashSet<String>();
        try (var query = db.prepareStatement("SELECT name FROM pragma_table_info('runtime_turn')"); var result = query.executeQuery()) {
            while (result.next()) columns.add(result.getString(1));
        }
        return columns.containsAll(Set.of("release_id", "release_content_digest"))
                ? ",t.release_id,t.release_content_digest\n" : ",NULL,NULL\n";
    }

    private static void validateSource(String release, String digest) {
        if (release == null && digest == null) return;
        if (!DiagnosticPolicy.isHash(release) || !DiagnosticPolicy.isHash(digest)) {
            throw new InstallRejected("DIAGNOSTIC_INSTALLATION_INVALID", "Historical run release identity is incomplete");
        }
    }

    private static JsonNode blockBody() {
        var root = DiagnosticPolicy.JSON.createObjectNode();
        var fields = root.putObject("fieldClassification");
        for (String field : DiagnosticPolicy.BODY_FIELDS) fields.put(field, "credential");
        return root;
    }

    private static List<Event> events(Connection db, String session, int turn, String runId, int maxBytes,
                                      boolean postgres) throws SQLException, IOException {
        String sql = postgres ? """
                SELECT seq,type,occurred_at,data,octet_length(data)
                FROM runtime_event WHERE session_id=? AND (data::jsonb->>'turn')::integer=?
                AND (data::jsonb->>'runId' IS NULL OR data::jsonb->>'runId'=?)
                ORDER BY seq
                """ : """
                SELECT seq,type,occurred_at,data,length(CAST(data AS BLOB))
                FROM runtime_event WHERE session_id=? AND json_extract(data,'$.turn')=?
                AND (json_extract(data,'$.runId') IS NULL OR json_extract(data,'$.runId')=?)
                ORDER BY seq
                """;
        try (var query = db.prepareStatement(sql)) {
            query.setString(1, session);
            query.setInt(2, turn);
            query.setString(3, runId);
            var result = new ArrayList<Event>();
            long bytes = 0;
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    bytes += rows.getLong(5) + 128;
                    if (bytes > maxBytes) throw tooLarge();
                    result.add(new Event(rows.getLong(1), rows.getString(2), rows.getLong(3),
                            DiagnosticPolicy.JSON.readTree(rows.getString(4))));
                }
            }
            return List.copyOf(result);
        }
    }

    private static List<Write> writes(Path runtimeRoot, RuntimeInstaller.Installation installation, String run, String release)
            throws SQLException {
        Path database = runtimeRoot.resolve("write-control.sqlite");
        if (!Files.isRegularFile(database, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var db = readOnly(database); var query = db.prepareStatement("""
                SELECT w.tool,w.state,w.arguments_sha,w.decided_at,w.reconciled_at
                FROM write_attempt w JOIN write_scope s ON s.id=1
                WHERE s.tenant=? AND s.app=? AND w.run=? AND w.release_id=? ORDER BY w.seq LIMIT 200
                """)) {
            query.setString(1, installation.tenant());
            query.setString(2, installation.appCode());
            query.setString(3, run);
            query.setString(4, release);
            var result = new ArrayList<Write>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String tool = rows.getString(1);
                    String status = rows.getString(2);
                    if (!DiagnosticPolicy.isIdentifier(tool) || !WRITE_STATES.contains(status)) continue;
                    String digest = rows.getString(3);
                    result.add(new Write(tool, status, DiagnosticPolicy.isHash(digest) ? digest : null,
                            nullableTime(rows.getObject(4)), nullableTime(rows.getObject(5))));
                }
            }
            return List.copyOf(result);
        }
    }

    private static List<Write> fullWrites(Connection db, String runId, String release) throws SQLException {
        try (var query = db.prepareStatement("""
                SELECT coalesce(a.tool,p.review_view->>'toolCode'),coalesce(a.state,p.state),
                       p.review_view->>'argumentsSha256',p.reviewed_at,
                       CASE WHEN a.operator_id IS NOT NULL THEN a.settled_at END
                FROM runtime_task t JOIN full_task q ON q.task_id=t.task_id
                JOIN full_write_approval p ON p.task_id=q.task_id
                LEFT JOIN full_write_attempt a ON a.approval_id=p.approval_id
                WHERE t.run_id=? AND q.release_id=?
                ORDER BY p.sequence LIMIT 200
                """)) {
            query.setString(1, runId);
            query.setString(2, release);
            var result = new ArrayList<Write>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String tool = rows.getString(1);
                    String state = rows.getString(2);
                    String digest = rows.getString(3);
                    if (!DiagnosticPolicy.isIdentifier(tool) || !WRITE_STATES.contains(state)) continue;
                    var reviewed = rows.getTimestamp(4);
                    var reconciled = rows.getTimestamp(5);
                    result.add(new Write(tool, state, DiagnosticPolicy.isHash(digest) ? digest : null,
                            reviewed == null ? null : reviewed.getTime(), reconciled == null ? null : reconciled.getTime()));
                }
            }
            return List.copyOf(result);
        }
    }

    private static Long nullableTime(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    static String safeStatus(String value) {
        return value == null ? "UNKNOWN" : switch (value) {
            case "RUNNING", "SUCCEEDED", "FAILED" -> value;
            default -> "UNKNOWN";
        };
    }

    static void requireId(String value) {
        if (value == null || !value.matches("r_[a-f0-9]{32}")) {
            throw new InstallRejected("DIAGNOSTIC_RUN_INVALID", "Specify an existing standalone run identifier");
        }
    }

    static InstallRejected missing() {
        return new InstallRejected("DIAGNOSTIC_RUN_NOT_FOUND", "No retained evidence exists for this run");
    }

    static InstallRejected tooLarge() {
        return new InstallRejected("DIAGNOSTIC_EVIDENCE_TOO_LARGE", "The run evidence exceeds the configured per-run capacity");
    }
}
