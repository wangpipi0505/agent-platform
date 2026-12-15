package cn.agentplatform.standalone;

import static cn.agentplatform.bundle.PortableDocumentTool.MAX_FILE_BYTES;
import static cn.agentplatform.bundle.PortableDocumentTool.MIME;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Document bytes share the session database and its backup, ownership and expiry boundary. */
final class LocalDocumentAssets {
    private static final long CAPACITY = 512L * 1024 * 1024;
    private static final String OWNED = """
            a.session_id=s.session_id AND s.tenant=? AND s.app_code=? AND s.user_key=? AND s.expires_at>?
            """;
    private final Path database;
    private final String tenant;
    private final String app;
    private final Clock clock;
    private final boolean installed;

    record File(String id, byte[] bytes, String digest) {}

    LocalDocumentAssets(Path database, String tenant, String app, Clock clock, boolean enabled) throws SQLException {
        this.database = database;
        this.tenant = tenant;
        this.app = app;
        this.clock = clock;
        if (enabled) initialize();
        try (var connection = open(); var sql = connection.createStatement();
                var row = sql.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='runtime_document_artifact'")) {
            this.installed = row.next();
        }
    }

    private void initialize() throws SQLException {
        try (var connection = open(); var sql = connection.createStatement()) {
            sql.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS runtime_document_artifact (
                      artifact_id TEXT PRIMARY KEY,
                      session_id TEXT NOT NULL REFERENCES runtime_session(session_id) ON DELETE CASCADE,
                      run_id TEXT REFERENCES runtime_turn(run_id) ON DELETE CASCADE,
                      request_id TEXT UNIQUE,
                      digest TEXT NOT NULL,
                      byte_count INTEGER NOT NULL CHECK (byte_count BETWEEN 4 AND 16777216),
                      body BLOB NOT NULL CHECK (length(body)=byte_count),
                      CHECK ((run_id IS NULL) = (request_id IS NULL))
                    )
                    """);
            sql.executeUpdate("CREATE INDEX IF NOT EXISTS runtime_document_by_run ON runtime_document_artifact(run_id)");
            sql.executeUpdate("CREATE INDEX IF NOT EXISTS runtime_document_by_session ON runtime_document_artifact(session_id)");
        }
    }

    void requireUploadSession(String user, String session) throws SQLException {
        try (var connection = open()) {
            requireSession(connection, user, session, null);
        }
    }

    LocalSessionAssets.ArtifactInfo upload(String user, String session, byte[] body) throws SQLException {
        requireDocumentBytes(body);
        String id = "art_" + UUID.randomUUID().toString().replace("-", "");
        String digest = digest(body);
        store(user, session, null, null, null, id, digest, body);
        return info(id, null, digest, body.length, null);
    }

    void requireInput(String user, String session, String artifact) throws SQLException {
        try (var connection = open()) {
            if (findInput(connection, user, session, artifact, false) == null) throw missing();
        }
    }

    File input(String user, String session, String artifact) throws SQLException {
        try (var connection = open()) {
            var file = findInput(connection, user, session, artifact, true);
            if (file == null || !file.digest().equals(digest(file.bytes()))) throw missing();
            return file;
        }
    }

    private File findInput(Connection connection, String user, String session, String artifact, boolean content) throws SQLException {
        if (!installed || !validArtifact(artifact)) return null;
        try (var query = connection.prepareStatement("SELECT a.digest," + (content ? "a.body" : "NULL") + """
                 FROM runtime_document_artifact a JOIN runtime_session s ON %s
                 WHERE a.artifact_id=? AND a.session_id=?
                """.formatted(OWNED))) {
            owner(query, user);
            query.setString(5, artifact);
            query.setString(6, session);
            try (var row = query.executeQuery()) {
                return row.next() ? new File(artifact, row.getBytes(2), row.getString(1)) : null;
            }
        }
    }

    LocalSessionAssets.ArtifactInfo archive(String user, String session, String run, String release, String requestId, String digest,
                                           byte[] body) throws SQLException {
        requireDocumentBytes(body);
        if (!requestId.matches("docx_[a-f0-9]{64}") || !digest.equals(digest(body))) throw invalidReceipt();
        // The download and later receipt recovery must address the same immutable local file.
        String id = "art_" + requestId.substring(5, 37);
        String releaseDigest = store(user, session, run, release, requestId, id, digest, body);
        return info(id, run, digest, body.length, releaseDigest);
    }

    private String store(String user, String session, String run, String release, String request, String id, String digest, byte[] body)
            throws SQLException {
        if (!installed) throw new SQLException("Document storage is not initialized");
        try (var connection = open(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                var scope = requireSession(connection, user, session, run);
                if (release != null && !release.equals(scope.releaseId())) throw invalidReceipt();
                if (request != null && recorded(connection, request, session, run, digest, body.length)) {
                    transaction.execute("COMMIT");
                    return scope.contentDigest();
                }
                pruneExpired(connection);
                try (var rows = transaction.executeQuery("SELECT coalesce(sum(byte_count),0) FROM runtime_document_artifact")) {
                    if (!rows.next() || rows.getLong(1) > CAPACITY - body.length) {
                        throw new RequestRejected(413, "ARTIFACT_CAPACITY_EXCEEDED", "Local document storage is at capacity");
                    }
                }
                try (var insert = connection.prepareStatement("""
                        INSERT INTO runtime_document_artifact(artifact_id, session_id, run_id, request_id, digest, byte_count, body)
                        VALUES(?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    insert.setString(1, id);
                    insert.setString(2, session);
                    insert.setString(3, run);
                    insert.setString(4, request);
                    insert.setString(5, digest);
                    insert.setInt(6, body.length);
                    insert.setBytes(7, body);
                    insert.executeUpdate();
                }
                transaction.execute("COMMIT");
                return scope.contentDigest();
            } catch (SQLException | RuntimeException failure) {
                try { transaction.execute("ROLLBACK"); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        }
    }

    private static boolean recorded(Connection connection, String request, String session, String run, String digest,
                                    int bytes) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT session_id,run_id,digest,byte_count FROM runtime_document_artifact WHERE request_id=?
                """)) {
            query.setString(1, request);
            try (var row = query.executeQuery()) {
                if (!row.next()) return false;
                if (!session.equals(row.getString(1)) || !run.equals(row.getString(2)) || !digest.equals(row.getString(3))
                        || bytes != row.getInt(4)) throw invalidReceipt();
                return true;
            }
        }
    }

    private void pruneExpired(Connection connection) throws SQLException {
        try (var delete = connection.prepareStatement("""
                DELETE FROM runtime_document_artifact WHERE session_id IN (
                  SELECT session_id FROM runtime_session WHERE tenant=? AND app_code=? AND expires_at<=?
                )
                """)) {
            delete.setString(1, tenant);
            delete.setString(2, app);
            delete.setLong(3, clock.millis());
            delete.executeUpdate();
        }
    }

    List<LocalSessionAssets.ArtifactInfo> list(String user, String run) throws SQLException {
        if (!installed) return List.of();
        try (var connection = open(); var query = connection.prepareStatement(("""
                SELECT a.artifact_id,a.digest,a.byte_count,t.release_content_digest FROM runtime_document_artifact a
                JOIN runtime_session s ON %s JOIN runtime_turn t ON t.run_id=a.run_id AND t.session_id=s.session_id
                WHERE t.run_id=? ORDER BY a.artifact_id
                """).formatted(OWNED))) {
            owner(query, user);
            query.setString(5, run);
            try (var rows = query.executeQuery()) {
                var infos = new ArrayList<LocalSessionAssets.ArtifactInfo>();
                while (rows.next()) infos.add(info(rows.getString(1), run, rows.getString(2), rows.getInt(3), rows.getString(4)));
                return List.copyOf(infos);
            }
        }
    }

    LocalSessionAssets.Attachment download(String user, String run, String id) throws SQLException {
        if (!installed || !validArtifact(id)) throw missing();
        try (var connection = open(); var query = connection.prepareStatement(("""
                SELECT a.digest,a.byte_count,t.release_content_digest,a.body FROM runtime_document_artifact a
                JOIN runtime_session s ON %s JOIN runtime_turn t ON t.run_id=a.run_id AND t.session_id=s.session_id
                WHERE t.run_id=? AND a.artifact_id=?
                """).formatted(OWNED))) {
            owner(query, user);
            query.setString(5, run);
            query.setString(6, id);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw missing();
                var bytes = row.getBytes(4);
                if (bytes.length != row.getInt(2) || !digest(bytes).equals(row.getString(1))) throw missing();
                return new LocalSessionAssets.Attachment(info(id, run, row.getString(1), bytes.length, row.getString(3)), bytes);
            }
        }
    }

    private record StoredScope(String releaseId, String contentDigest) {}

    private StoredScope requireSession(Connection connection, String user, String session, String run) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT t.release_id,t.release_content_digest FROM runtime_session s
                LEFT JOIN runtime_turn t ON t.session_id=s.session_id AND t.run_id=?
                WHERE s.tenant=? AND s.app_code=? AND s.user_key=? AND s.expires_at>? AND s.session_id=?
                  AND ((? IS NOT NULL AND t.run_id IS NOT NULL) OR
                    (? IS NULL AND NOT EXISTS (SELECT 1 FROM runtime_task q WHERE q.session_id=s.session_id)))
                """)) {
            query.setString(1, run);
            query.setString(2, tenant);
            query.setString(3, app);
            query.setString(4, user);
            query.setLong(5, clock.millis());
            query.setString(6, session);
            query.setString(7, run);
            query.setString(8, run);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw missing();
                return new StoredScope(row.getString(1), row.getString(2));
            }
        }
    }

    private void owner(java.sql.PreparedStatement query, String user) throws SQLException {
        query.setString(1, tenant);
        query.setString(2, app);
        query.setString(3, user);
        query.setLong(4, clock.millis());
    }

    private Connection open() throws SQLException {
        var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=rw");
        try (var configuration = connection.createStatement()) {
            configuration.execute("PRAGMA foreign_keys=ON");
            configuration.execute("PRAGMA busy_timeout=5000");
            return connection;
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
    }

    private static LocalSessionAssets.ArtifactInfo info(String id, String run, String digest, int bytes, String published) {
        return new LocalSessionAssets.ArtifactInfo(id, run, run == null ? null : "/v1/runs/" + run + "/artifacts/" + id + "/download",
                MIME, bytes, digest, published == null ? null : published.replaceFirst("^sha256:", ""));
    }

    private static boolean validArtifact(String value) { return value != null && value.matches("art_[a-f0-9]{32}"); }

    static void requireDocumentBytes(byte[] bytes) {
        if (bytes.length > MAX_FILE_BYTES) {
            throw new RequestRejected(413, "ARTIFACT_SIZE_LIMIT", "The file exceeds the DOCX limit");
        }
        if (bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K' || bytes[2] != 3 || bytes[3] != 4) {
            throw new RequestRejected(415, "ARTIFACT_FORMAT_UNSUPPORTED", "The file must be a DOCX document");
        }
    }

    private static String digest(byte[] bytes) { return ConfirmedWrites.digest(bytes).substring("sha256:".length()); }

    private static RequestRejected missing() {
        return new RequestRejected(404, "ARTIFACT_NOT_FOUND", "The requested document is unavailable");
    }

    private static InstallRejected invalidReceipt() {
        return new InstallRejected("DOCUMENT_RECEIPT_INVALID", "The document result does not match the original invocation");
    }
}
