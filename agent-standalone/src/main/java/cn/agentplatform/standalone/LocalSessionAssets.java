package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/** The same persisted owner scope controls local retrieval and download. */
final class LocalSessionAssets {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_ARTIFACT_BYTES = 1024 * 1024;
    static final int FULL_EVENT_WINDOW = 8192;
    static final int FULL_MESSAGE_WINDOW = 2048;
    static final int FULL_MESSAGE_BYTES = 128 * 1024;
    static final int FULL_RETRIEVAL_BYTES = 16 * 1024;
    static final String FULL_RETRIEVAL_SQL = """
            WITH event_window AS MATERIALIZED (
                SELECT session_id,seq,type,occurred_at FROM runtime_event
                WHERE session_id=? ORDER BY seq DESC LIMIT %d
            ), message_window AS MATERIALIZED (
                SELECT session_id,seq,type,occurred_at FROM event_window
                WHERE type IN ('user/message','assistant/message') ORDER BY seq DESC LIMIT %d
            ), matched AS (
                SELECT candidate.seq,candidate.type,candidate.occurred_at,decoded.message->>'text' AS text,
                       strpos(lower(decoded.message->>'text'),lower(?)) AS match_at
                FROM message_window candidate CROSS JOIN LATERAL (
                    SELECT CASE WHEN octet_length(event.data)<=%d THEN event.data::jsonb END AS message
                    FROM runtime_event event WHERE event.session_id=candidate.session_id AND event.seq=candidate.seq LIMIT 1
                ) decoded
                WHERE jsonb_typeof(decoded.message->'text')='string'
            )
            SELECT seq,type,occurred_at,substr(text,greatest(1,match_at-64),384)
            FROM matched WHERE match_at>0 ORDER BY seq DESC LIMIT ?
            """.formatted(FULL_EVENT_WINDOW, FULL_MESSAGE_WINDOW, FULL_MESSAGE_BYTES);
    private static final String LITE_RETRIEVAL_SQL = """
            WITH recent AS (
                SELECT seq,type,occurred_at,json_extract(data,'$.text') AS text
                FROM runtime_event WHERE session_id=?
                    AND type IN ('user/message','assistant/message') AND json_type(data,'$.text')='text'
                ORDER BY seq DESC LIMIT 200
            ), matched AS (
                SELECT seq,type,occurred_at,text,instr(lower(text),lower(?)) AS match_at FROM recent
            )
            SELECT seq,type,occurred_at,substr(text,max(1,match_at-64),384)
            FROM matched WHERE match_at>0 ORDER BY seq DESC LIMIT ?
            """;
    private static final String NOT_FOUND = "RESOURCE_NOT_FOUND";
    private final Path database;
    private final FullPostgres postgres;
    private final String tenant;
    private final String application;
    private final Clock clock;
    private final LocalDocumentAssets documents;
    private final boolean documentUploads;

    record ArtifactInfo(String artifactId, String runId, String downloadPath, String mediaType,
                        int bytes, String digest, String publishedDigest) {}

    record Attachment(ArtifactInfo info, byte[] content) {
        Attachment {
            content = content.clone();
        }

        @Override
        public byte[] content() {
            return content.clone();
        }

        String fileName() {
            return info.artifactId() + (cn.agentplatform.bundle.PortableDocumentTool.MIME.equals(info.mediaType()) ? ".docx" : ".json");
        }
    }

    private record Run(String session, int turn, String state, String publishedDigest) {}

    LocalSessionAssets(Path database, String tenant, String application, Clock clock) {
        this(database, null, tenant, application, clock, null, false);
    }

    LocalSessionAssets(FullPostgres postgres, RuntimeInstaller.Installation candidate, Clock clock) {
        this(null, postgres, candidate.tenant(), candidate.appCode(), clock, null, false);
    }

    LocalSessionAssets(Path database, String tenant, String application, Clock clock, LocalDocumentAssets documents,
                       boolean documentUploads) {
        this(database, null, tenant, application, clock, documents, documentUploads);
    }

    private LocalSessionAssets(Path database, FullPostgres postgres, String tenant, String application, Clock clock,
                               LocalDocumentAssets documents, boolean documentUploads) {
        this.database = database;
        this.postgres = postgres;
        this.tenant = tenant;
        this.application = application;
        this.clock = clock;
        this.documents = documents;
        this.documentUploads = documentUploads;
    }

    LocalDocumentAssets documents() { return documents; }

    boolean documentUploads() { return documentUploads; }

    ObjectNode retrieve(String user, String session, String run, String text, int limit) throws SQLException {
        if (text == null || text.isBlank() || text.length() > 256 || limit < 1 || limit > 20) {
            throw new RequestRejected(400, "RETRIEVAL_INPUT_INVALID", "Provide a query and a limit from 1 to 20");
        }
        try (var connection = readOnly()) {
            // A task-internal session is reachable here only by its already scoped runtime invocation.
            requireSession(connection, user, session, run);
            var result = JSON.createObjectNode().put("sessionId", session);
            var items = result.putArray("items");
            // PostgreSQL first bounds the backward scan on the existing (session_id, seq) primary key.
            boolean full = postgres != null;
            try (var query = connection.prepareStatement(full ? FULL_RETRIEVAL_SQL : LITE_RETRIEVAL_SQL)) {
                query.setString(1, session);
                query.setString(2, text);
                query.setInt(3, limit);
                try (var rows = query.executeQuery()) {
                    int bytes = full ? result.toString().getBytes(UTF_8).length : 0;
                    while (rows.next()) {
                        var item = messageItem(rows);
                        if (full) {
                            bytes += item.toString().getBytes(UTF_8).length + (items.isEmpty() ? 0 : 1);
                            if (bytes > FULL_RETRIEVAL_BYTES) break;
                        }
                        items.add(item);
                    }
                }
            }
            return result;
        }
    }

    private static ObjectNode messageItem(ResultSet row) throws SQLException {
        return JSON.createObjectNode().put("seq", row.getLong(1))
                .put("role", "assistant/message".equals(row.getString(2)) ? "assistant" : "user")
                .put("occurredAt", Instant.ofEpochMilli(row.getLong(3)).toString())
                .put("text", row.getString(4));
    }

    List<ArtifactInfo> artifacts(String user, String runId) throws SQLException {
        return artifacts(user, runId, true);
    }

    List<ArtifactInfo> artifacts(String user, String runId, boolean includeDocuments) throws SQLException {
        try (var connection = readOnly()) {
            var run = requireRun(connection, user, runId, NOT_FOUND);
            var attachment = result(connection, runId, run);
            var result = new java.util.ArrayList<ArtifactInfo>();
            if (attachment != null) result.add(attachment.info());
            if (includeDocuments) result.addAll(documentArtifacts(user, runId));
            return List.copyOf(result);
        }
    }

    List<ArtifactInfo> documentArtifacts(String user, String run) throws SQLException {
        return documents == null ? List.of() : documents.list(user, run);
    }

    Attachment download(String user, String runId, String artifactId) throws SQLException {
        if (documents != null && artifactId.matches("art_[a-f0-9]{32}")) return documents.download(user, runId, artifactId);
        if (!validRun(runId) || !artifactId(runId).equals(artifactId)) throw notFound("ARTIFACT_NOT_FOUND");
        try (var connection = readOnly()) {
            var run = requireRun(connection, user, runId, "ARTIFACT_NOT_FOUND");
            var attachment = result(connection, runId, run);
            if (attachment == null) throw notFound("ARTIFACT_NOT_FOUND");
            return attachment;
        }
    }

    private Attachment result(Connection connection, String runId, Run run) throws SQLException {
        if (!"SUCCEEDED".equals(run.state()) || run.publishedDigest() == null) return null;
        // The run transition and its assistant message commit in the same state transaction.
        String turn = postgres == null ? "json_extract(data,'$.turn')=?" : "data::jsonb->'turn'=to_jsonb(CAST(? AS INTEGER))";
        String bytes = postgres == null ? "length(CAST(json_extract(data,'$.text') AS BLOB))"
                : "octet_length(data::jsonb->>'text')";
        try (var query = connection.prepareStatement("""
                SELECT CASE WHEN %s<=? THEN %s ELSE NULL END FROM runtime_event
                WHERE session_id=? AND type='assistant/message' AND %s AND %s
                ORDER BY seq LIMIT 2
                """.formatted(bytes, messageText(), turn, textMessage()))) {
            query.setInt(1, MAX_ARTIFACT_BYTES);
            query.setString(2, run.session());
            query.setInt(3, run.turn());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return null;
                String output = rows.getString(1);
                if (output == null || rows.next()) return null;
                byte[] content = JSON.createObjectNode().put("text", output).toString().getBytes(UTF_8);
                if (content.length > MAX_ARTIFACT_BYTES) return null;
                String id = artifactId(runId);
                var info = new ArtifactInfo(id, runId, "/v1/runs/" + runId + "/artifacts/" + id + "/download",
                        "application/json", content.length, ConfirmedWrites.digest(content).substring(7), run.publishedDigest());
                return new Attachment(info, content);
            }
        }
    }

    private String messageText() {
        return postgres == null ? "json_extract(data,'$.text')" : "data::jsonb->>'text'";
    }

    private String textMessage() {
        return postgres == null ? "json_type(data,'$.text')='text'" : "jsonb_typeof(data::jsonb->'text')='string'";
    }

    private void requireSession(Connection connection, String user, String session, String run) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT 1 FROM runtime_session s
                WHERE s.session_id=? AND s.tenant=? AND s.app_code=? AND s.user_key=? AND s.expires_at>?
                   AND ((? IS NULL AND NOT EXISTS (
                            SELECT 1 FROM runtime_task q WHERE q.session_id=s.session_id
                        )) OR EXISTS (
                            SELECT 1 FROM runtime_turn t WHERE t.session_id=s.session_id AND t.run_id=?
                        ))
                """)) {
            query.setString(1, session);
            query.setString(2, tenant);
            query.setString(3, application);
            query.setString(4, user);
            query.setLong(5, clock.millis());
            query.setString(6, run);
            query.setString(7, run);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw notFound(NOT_FOUND);
            }
        }
    }

    private Run requireRun(Connection connection, String user, String run, String missingCode) throws SQLException {
        if (!validRun(run)) throw notFound(missingCode);
        try (var query = connection.prepareStatement("""
                SELECT s.session_id,t.turn_no,t.status,t.release_content_digest
                FROM runtime_turn t JOIN runtime_session s ON t.session_id=s.session_id
                WHERE t.run_id=? AND s.tenant=? AND s.app_code=? AND s.user_key=? AND s.expires_at>?
                """)) {
            query.setString(1, run);
            query.setString(2, tenant);
            query.setString(3, application);
            query.setString(4, user);
            query.setLong(5, clock.millis());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw notFound(missingCode);
                return new Run(rows.getString(1), rows.getInt(2), rows.getString(3), publishedDigest(rows.getString(4)));
            }
        }
    }

    private Connection readOnly() throws SQLException {
        if (postgres == null && !Files.isRegularFile(database, NOFOLLOW_LINKS)) throw new SQLException("Missing runtime state");
        var connection = postgres == null
                ? DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro") : postgres.open();
        try {
            if (postgres != null) {
                connection.setReadOnly(true);
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            }
            connection.setAutoCommit(false);
            return connection;
        } catch (SQLException broken) {
            try {
                connection.close();
            } catch (SQLException close) {
                broken.addSuppressed(close);
            }
            throw broken;
        }
    }

    private static String publishedDigest(String value) {
        if (value == null) return null;
        if (value.matches("sha256:[a-f0-9]{64}")) return value.substring(7);
        return value.matches("[a-f0-9]{64}") ? value : null;
    }

    private static boolean validRun(String value) {
        return value != null && value.matches("r_[a-f0-9]{32}");
    }

    private static String artifactId(String runId) {
        return "task_result_" + runId.substring(2);
    }

    private static RequestRejected notFound(String code) {
        return new RequestRejected(404, code, "The requested session asset is unavailable");
    }
}
