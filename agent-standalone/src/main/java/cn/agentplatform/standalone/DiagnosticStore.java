package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class DiagnosticStore {
    private static final String FILE_NAME = "diagnostic-evidence.sqlite";
    private static final int MAX_STORED_RUN_BYTES = 32 * 1024 * 1024;
    private final Path database;
    private final FullPostgres postgres;
    private final String tenant;
    private final String app;
    private final DiagnosticPolicy.Limits limits;
    private final Clock clock;

    enum Capture { SAVED, ALREADY_RETAINED, CAPACITY_REACHED, PAUSED, EXPIRED }
    record Preview(String runId, String releaseId, String status, String recordedAt, long bytes) {}
    record Purge(int deleted, long retainedBytes, boolean paused) {}
    record Audit(String reportId, String runId, String operator, String profile, String policyId, String decision,
                 boolean exported, String recordedAt) {}

    DiagnosticStore(Path root, RuntimeInstaller.Installation installation, DiagnosticPolicy.Limits limits, Clock clock) {
        this(root.resolve(FILE_NAME), null, installation, limits, clock);
    }

    DiagnosticStore(FullPostgres postgres, RuntimeInstaller.Installation installation, DiagnosticPolicy.Limits limits,
                    Clock clock) {
        this(null, postgres, installation, limits, clock);
    }

    private DiagnosticStore(Path database, FullPostgres postgres, RuntimeInstaller.Installation installation,
                            DiagnosticPolicy.Limits limits, Clock clock) {
        this.database = database;
        this.postgres = postgres;
        this.tenant = installation.tenant();
        this.app = installation.appCode();
        this.limits = limits;
        this.clock = clock;
    }

    void initialize(boolean managed) throws SQLException, IOException {
        initialize(managed, null);
    }

    void initialize(boolean managed, DiagnosticPolicy.Deployment deployment) throws SQLException, IOException {
        if (postgres != null) {
            initializePostgres(managed, deployment);
            return;
        }
        checkLocation();
        Files.createDirectories(database.getParent());
        try (var db = writeConnection(); var sql = db.createStatement()) {
            sql.execute("PRAGMA auto_vacuum=INCREMENTAL");
            db.setAutoCommit(false);
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS diagnostic_scope (
                      id INTEGER PRIMARY KEY CHECK(id=1), tenant TEXT NOT NULL, app TEXT NOT NULL,
                      managed INTEGER NOT NULL DEFAULT 0, paused INTEGER NOT NULL DEFAULT 0,
                      purged_before INTEGER, configuration TEXT, policy_digest TEXT
                    )
                    """);
            try (var add = db.prepareStatement("INSERT OR IGNORE INTO diagnostic_scope(id,tenant,app) VALUES(1,?,?)")) {
                add.setString(1, tenant);
                add.setString(2, app);
                add.executeUpdate();
            }
            ensureBindingColumns(db);
            var binding = scope(db).deployment;
            if (managed && deployment != null) {
                if (binding != null && !binding.configuration().equals(deployment.configuration())) throw policyDenied();
                try (var bind = db.prepareStatement("""
                        UPDATE diagnostic_scope SET managed=1,configuration=?,policy_digest=? WHERE id=1
                        """)) {
                    bind.setString(1, deployment.configuration());
                    bind.setString(2, deployment.policyDigest());
                    bind.executeUpdate();
                }
            }
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS diagnostic_run (
                      run_id TEXT PRIMARY KEY, release_id TEXT NOT NULL, status TEXT NOT NULL,
                      recorded_at INTEGER NOT NULL, expires_at INTEGER NOT NULL,
                      bytes INTEGER NOT NULL CHECK(bytes>0), payload BLOB NOT NULL
                    )
                    """);
            sql.execute("CREATE INDEX IF NOT EXISTS diagnostic_run_recorded ON diagnostic_run(recorded_at DESC,run_id)");
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS diagnostic_export_audit (
                      report_id TEXT PRIMARY KEY, run_id TEXT NOT NULL, operator TEXT NOT NULL, profile TEXT NOT NULL,
                      policy_id TEXT, decision TEXT NOT NULL, exported INTEGER NOT NULL DEFAULT 0, recorded_at INTEGER NOT NULL
                    )
                    """);
            if (managed && deployment == null) sql.executeUpdate("UPDATE diagnostic_scope SET managed=1 WHERE id=1");
            db.commit();
        }
    }

    private void initializePostgres(boolean managed, DiagnosticPolicy.Deployment deployment) throws SQLException {
        try (var db = writeConnection()) {
            db.setAutoCommit(false);
            try (var add = db.prepareStatement("""
                    INSERT INTO diagnostic_scope(id,tenant,app,managed,configuration,policy_digest)
                    VALUES(1,?,?,?,?,?) ON CONFLICT(id) DO NOTHING
                    """)) {
                add.setString(1, tenant);
                add.setString(2, app);
                add.setBoolean(3, managed);
                add.setString(4, deployment == null ? null : deployment.configuration());
                add.setString(5, deployment == null ? null : deployment.policyDigest());
                add.executeUpdate();
            }
            lockScope(db);
            var active = scope(db).deployment;
            if (managed) {
                // All workers share one policy. A second process cannot silently change its export allowlist.
                if (active != null && !active.equals(deployment)) throw policyDenied();
                try (var bind = db.prepareStatement("""
                        UPDATE diagnostic_scope SET managed=true,configuration=?,policy_digest=? WHERE id=1
                        """)) {
                    bind.setString(1, deployment == null ? null : deployment.configuration());
                    bind.setString(2, deployment == null ? null : deployment.policyDigest());
                    bind.executeUpdate();
                }
            }
            db.commit();
        }
    }

    boolean managed() throws SQLException {
        if (!exists()) return false;
        try (var db = readConnection()) {
            return scope(db).managed;
        }
    }

    boolean paused() throws SQLException {
        if (!exists()) return false;
        try (var db = readConnection()) {
            return scope(db).paused;
        }
    }

    boolean checkDeployment(DiagnosticPolicy.Deployment deployment) throws SQLException {
        if (!exists()) return false;
        try (var db = readConnection()) {
            var binding = scope(db).deployment;
            if (binding == null) return false;
            if (!binding.equals(deployment)) throw policyDenied();
            return true;
        }
    }

    private record Scope(boolean managed, boolean paused, long purgedBefore, DiagnosticPolicy.Deployment deployment) {}

    private Scope scope(Connection db) throws SQLException {
        boolean hasBinding = postgres != null
                || hasScopeColumn(db, "configuration") && hasScopeColumn(db, "policy_digest");
        String sql = "SELECT tenant,app,managed,paused,purged_before"
                + (hasBinding ? ",configuration,policy_digest" : ",NULL,NULL") + " FROM diagnostic_scope WHERE id=1";
        try (var query = db.prepareStatement(sql);
             var result = query.executeQuery()) {
            if (!result.next() || !tenant.equals(result.getString(1)) || !app.equals(result.getString(2))) {
                throw new InstallRejected("DIAGNOSTIC_SCOPE_INVALID", "Diagnostic evidence belongs to another installation");
            }
            boolean managed = result.getBoolean(3);
            boolean paused = result.getBoolean(4);
            long purgedBefore = result.getLong(5);
            if (result.wasNull()) purgedBefore = Long.MIN_VALUE;
            String configuration = result.getString(6);
            String digest = result.getString(7);
            if (configuration == null && digest == null) return new Scope(managed, paused, purgedBefore, null);
            if (configuration == null || !DiagnosticPolicy.isHash(digest)) throw policyDenied();
            return new Scope(managed, paused, purgedBefore, new DiagnosticPolicy.Deployment(configuration, digest));
        }
    }

    private static boolean hasScopeColumn(Connection db, String name) throws SQLException {
        try (var check = db.prepareStatement("SELECT 1 FROM pragma_table_info('diagnostic_scope') WHERE name=?")) {
            check.setString(1, name);
            try (var result = check.executeQuery()) {
                return result.next();
            }
        }
    }

    private static void ensureBindingColumns(Connection db) throws SQLException {
        try (var migration = db.createStatement()) {
            if (!hasScopeColumn(db, "configuration")) migration.executeUpdate("ALTER TABLE diagnostic_scope ADD COLUMN configuration TEXT");
            if (!hasScopeColumn(db, "policy_digest")) migration.executeUpdate("ALTER TABLE diagnostic_scope ADD COLUMN policy_digest TEXT");
        }
    }

    private static InstallRejected policyDenied() {
        return new InstallRejected("DIAGNOSTIC_DEPLOYMENT_POLICY_MISMATCH",
                "Use the deployed diagnostic configuration; restart the runtime after an authorized policy edit");
    }

    boolean isExpiredOrPurged(long recordedAt) throws SQLException {
        if (recordedAt < cutoff()) return true;
        if (!exists()) return false;
        try (var db = readConnection()) {
            return recordedAt < scope(db).purgedBefore;
        }
    }

    Capture retain(DiagnosticEvidence.Run run) throws IOException, SQLException {
        if (run.recordedAt() < cutoff()) return Capture.EXPIRED;
        byte[] payload = DiagnosticPolicy.JSON.writeValueAsBytes(run);
        if (payload.length > limits.evidenceBytes()) throw DiagnosticEvidence.tooLarge();
        try (var db = writeConnection()) {
            db.setAutoCommit(false);
            lockScope(db);
            var scope = scope(db);
            if (scope.paused) {
                db.rollback();
                return Capture.PAUSED;
            }
            if (run.recordedAt() < scope.purgedBefore) return Capture.EXPIRED;
            try (var query = db.prepareStatement("SELECT 1 FROM diagnostic_run WHERE run_id=?")) {
                query.setString(1, run.id());
                try (var result = query.executeQuery()) {
                    if (result.next()) return Capture.ALREADY_RETAINED;
                }
            }
            if (retainedBytes(db) > limits.totalBytes() - payload.length) {
                try (var update = db.createStatement()) {
                    update.executeUpdate("UPDATE diagnostic_scope SET paused=true WHERE id=1");
                }
                db.commit();
                return Capture.CAPACITY_REACHED;
            }
            try (var insert = db.prepareStatement("""
                    INSERT INTO diagnostic_run(run_id,release_id,status,recorded_at,expires_at,bytes,payload)
                    VALUES(?,?,?,?,?,?,?)
                    """)) {
                insert.setString(1, run.id());
                insert.setString(2, run.releaseId());
                insert.setString(3, run.status());
                insert.setLong(4, run.recordedAt());
                insert.setLong(5, Instant.ofEpochMilli(run.recordedAt()).plus(Duration.ofDays(limits.retentionDays())).toEpochMilli());
                insert.setInt(6, payload.length);
                insert.setBytes(7, payload);
                insert.executeUpdate();
            }
            db.commit();
            return Capture.SAVED;
        }
    }

    DiagnosticEvidence.Run load(String runId) throws IOException, SQLException {
        DiagnosticEvidence.requireId(runId);
        if (!exists()) throw DiagnosticEvidence.missing();
        try (var db = readConnection(); var query = db.prepareStatement("""
                SELECT payload FROM diagnostic_run
                WHERE run_id=? AND recorded_at>=? AND expires_at>? AND bytes<=? AND length(payload)=bytes
                """)) {
            scope(db);
            query.setString(1, runId);
            query.setLong(2, cutoff());
            query.setLong(3, clock.millis());
            query.setInt(4, MAX_STORED_RUN_BYTES);
            try (var result = query.executeQuery()) {
                if (!result.next()) throw DiagnosticEvidence.missing();
                var run = DiagnosticPolicy.JSON.readValue(result.getBytes(1), DiagnosticEvidence.Run.class);
                if (!runId.equals(run.id()) || !app.equals(run.appCode())) {
                    throw new InstallRejected("DIAGNOSTIC_SCOPE_INVALID", "The retained run identity is inconsistent");
                }
                return run;
            }
        }
    }

    List<Preview> list(String status, Instant since, int limit) throws SQLException {
        if (!exists()) return List.of();
        try (var db = readConnection(); var query = db.prepareStatement("""
                SELECT run_id,release_id,status,recorded_at,bytes FROM diagnostic_run
                WHERE recorded_at>=? AND expires_at>? AND (CAST(? AS TEXT) IS NULL OR status=?)
                ORDER BY recorded_at DESC,run_id LIMIT ?
                """)) {
            scope(db);
            query.setLong(1, Math.max(cutoff(), since == null ? Long.MIN_VALUE : since.toEpochMilli()));
            query.setLong(2, clock.millis());
            query.setString(3, status);
            query.setString(4, status);
            query.setInt(5, limit);
            var entries = new ArrayList<Preview>();
            try (var result = query.executeQuery()) {
                while (result.next()) {
                    entries.add(new Preview(result.getString(1), result.getString(2), result.getString(3),
                            Instant.ofEpochMilli(result.getLong(4)).toString(), result.getLong(5)));
                }
            }
            return List.copyOf(entries);
        }
    }

    Purge purge(Instant before) throws SQLException, IOException {
        if (!exists()) initialize(false);
        try (var db = writeConnection()) {
            db.setAutoCommit(false);
            lockScope(db);
            var retained = scope(db);
            int removed;
            try (var delete = db.prepareStatement("DELETE FROM diagnostic_run WHERE recorded_at<?")) {
                delete.setLong(1, before.toEpochMilli());
                removed = delete.executeUpdate();
            }
            long bytes = retainedBytes(db);
            boolean paused = bytes >= limits.totalBytes();
            try (var update = db.prepareStatement("""
                    UPDATE diagnostic_scope
                    SET paused=?, purged_before=? WHERE id=1
                    """)) {
                update.setBoolean(1, paused);
                update.setLong(2, Math.max(retained.purgedBefore(), before.toEpochMilli()));
                update.executeUpdate();
            }
            db.commit();
            if (postgres == null) {
                db.setAutoCommit(true);
                try (var vacuum = db.createStatement()) {
                    vacuum.execute("PRAGMA incremental_vacuum");
                }
            }
            return new Purge(removed, bytes, paused);
        }
    }

    void audit(String reportId, String runId, String profile, String policyId, String decision) throws IOException, SQLException {
        if (!exists()) initialize(false);
        try (var db = writeConnection(); var insert = db.prepareStatement("""
                INSERT INTO diagnostic_export_audit(report_id,run_id,operator,profile,policy_id,decision,recorded_at)
                VALUES(?,?,?,?,?,?,?)
                """)) {
            scope(db);
            insert.setString(1, reportId);
            insert.setString(2, runId);
            insert.setString(3, ProcessHandle.current().info().user().orElse("local-operator"));
            insert.setString(4, profile);
            insert.setString(5, policyId);
            insert.setString(6, decision);
            insert.setLong(7, clock.millis());
            insert.executeUpdate();
        }
    }

    void exported(String reportId) throws SQLException {
        try (var db = writeConnection(); var update = db.prepareStatement("""
                UPDATE diagnostic_export_audit SET exported=true WHERE report_id=?
                """)) {
            scope(db);
            update.setString(1, reportId);
            update.executeUpdate();
        }
    }

    Map<String, Object> show(String reportId) throws SQLException {
        if (!exists() || !DiagnosticPolicy.isIdentifier(reportId)) throw DiagnosticEvidence.missing();
        try (var db = readConnection(); var query = db.prepareStatement("""
                SELECT run_id,operator,profile,policy_id,decision,exported,recorded_at
                FROM diagnostic_export_audit WHERE report_id=?
                """)) {
            scope(db);
            query.setString(1, reportId);
            try (var result = query.executeQuery()) {
                if (!result.next()) throw DiagnosticEvidence.missing();
                return Map.of("audit", new Audit(reportId, result.getString(1), result.getString(2),
                        result.getString(3), result.getString(4), result.getString(5), result.getBoolean(6),
                        Instant.ofEpochMilli(result.getLong(7)).toString()));
            }
        }
    }

    private long cutoff() {
        return clock.instant().minus(Duration.ofDays(limits.retentionDays())).toEpochMilli();
    }

    private long retainedBytes(Connection db) throws SQLException {
        try (var query = db.createStatement(); var result = query.executeQuery("SELECT coalesce(sum(bytes),0) FROM diagnostic_run")) {
            return result.next() ? result.getLong(1) : 0;
        }
    }

    private boolean exists() throws SQLException {
        if (postgres != null) {
            try (var db = readConnection(); var rows = db.createStatement();
                 var result = rows.executeQuery("SELECT 1 FROM diagnostic_scope WHERE id=1")) {
                return result.next();
            }
        }
        checkLocation();
        return Files.isRegularFile(database, NOFOLLOW_LINKS);
    }

    private void checkLocation() {
        if (Files.exists(database, NOFOLLOW_LINKS) && !Files.isRegularFile(database, NOFOLLOW_LINKS)) {
            throw new InstallRejected("DIAGNOSTIC_STORAGE_INVALID", "Diagnostic evidence requires a local regular database file");
        }
    }

    private void lockScope(Connection db) throws SQLException {
        // Serialize the capacity check and purge across collectors, including workers on separate hosts.
        try (var lock = db.createStatement()) {
            lock.executeUpdate("UPDATE diagnostic_scope SET paused=paused WHERE id=1");
        }
    }

    private Connection readConnection() throws SQLException {
        if (postgres == null) return DiagnosticEvidence.readOnly(database);
        var db = postgres.open();
        try {
            db.setReadOnly(true);
            return db;
        } catch (SQLException failure) {
            db.close();
            throw failure;
        }
    }

    private Connection writeConnection() throws SQLException {
        if (postgres != null) return postgres.open();
        checkLocation();
        var db = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=rwc");
        try (var sql = db.createStatement()) {
            sql.execute("PRAGMA busy_timeout=5000");
            return db;
        } catch (SQLException failure) {
            db.close();
            throw failure;
        }
    }
}
