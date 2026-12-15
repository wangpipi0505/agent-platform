package cn.agentplatform.standalone;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import org.postgresql.Driver;
import org.postgresql.PGProperty;

/** Deployment-owned PostgreSQL connection and immutable schema preparation for an independent full runtime. */
final class FullPostgres {
    private static final String SCHEMA = "agent_runtime";
    private static final long SCHEMA_LOCK = 5714865924316923216L;
    private static final String RESOURCE_DIR = "/db/agent-runtime/";
    private static final List<String> MIGRATION_FILES = List.of(
            "V001__full_deployment.sql", "V002__full_task_journal.sql", "V003__full_session_state.sql",
            "V004__full_write_approval.sql", "V005__full_diagnostics.sql");
    private static final List<String> V4_TABLES = List.of(
            "full_schema_migration", "full_deployment", "full_task", "full_task_step", "full_write_attempt", "full_write_approval",
            "runtime_session", "runtime_turn", "runtime_event", "runtime_task", "runtime_plan");
    private static final List<String> DIAGNOSTIC_TABLES = List.of("diagnostic_scope", "diagnostic_run", "diagnostic_export_audit");
    private static final Set<String> CONFIG_FIELDS = Set.of(
            "host", "port", "database", "user", "secretRef", "sslMode", "sslRootCert");
    private static final String DB_NAME = "[A-Za-z0-9_][A-Za-z0-9_-]{0,62}";
    private static final String DNS_LABEL = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?";
    private static final Driver DRIVER = new Driver();

    private final String database;
    private final Path configDirectory;
    private final String secretReference;
    private final Properties connectionOptions;
    private volatile Prepared checkedDeployment;

    private FullPostgres(String database, Path configDirectory, String secretReference, Properties connectionOptions) {
        this.database = database;
        this.configDirectory = configDirectory;
        this.secretReference = secretReference;
        this.connectionOptions = connectionOptions;
    }

    /** Parsing is side-effect free. The installer verifies the signed delivery before prepare or check. */
    static FullPostgres read(JsonNode config, Path configDirectory) {
        if (config == null || !config.isObject() || configDirectory == null) throw invalidConfiguration();
        for (var fields = config.fieldNames(); fields.hasNext();) {
            if (!CONFIG_FIELDS.contains(fields.next())) throw invalidConfiguration();
        }
        String host = host(required(config, "host"));
        String database = required(config, "database");
        String user = required(config, "user");
        String secret = required(config, "secretRef");
        if (!database.matches(DB_NAME) || Set.of("postgres", "template0", "template1").contains(database)
                || !user.matches(DB_NAME) || !LocalSecret.reference(secret)) throw invalidConfiguration();
        if (secret.startsWith("file:")) path(configDirectory, secret.substring(5));

        String sslMode = config.has("sslMode") ? required(config, "sslMode") : "verify-full";
        boolean loopback = "127.0.0.1".equals(host) || "::1".equals(host);
        if (!"verify-full".equals(sslMode) && !("disable".equals(sslMode) && loopback)) throw invalidConfiguration();
        if ("disable".equals(sslMode) && config.has("sslRootCert")) throw invalidConfiguration();
        int port = 5432;
        if (config.has("port")) {
            var configuredPort = config.get("port");
            if (!configuredPort.isIntegralNumber() || !configuredPort.canConvertToInt()) throw invalidConfiguration();
            port = configuredPort.intValue();
            if (port < 1 || port > 65535) throw invalidConfiguration();
        }

        var options = new Properties();
        PGProperty.PG_HOST.set(options, host);
        PGProperty.PG_PORT.set(options, port);
        PGProperty.USER.set(options, user);
        PGProperty.CURRENT_SCHEMA.set(options, SCHEMA);
        PGProperty.APPLICATION_NAME.set(options, "agent-standalone-full");
        PGProperty.GSS_ENC_MODE.set(options, "disable");
        PGProperty.SSL_MODE.set(options, sslMode);
        PGProperty.CONNECT_TIMEOUT.set(options, 5);
        PGProperty.SOCKET_TIMEOUT.set(options, 20);
        PGProperty.TCP_KEEP_ALIVE.set(options, true);
        if (config.has("sslRootCert")) {
            PGProperty.SSL_ROOT_CERT.set(options, path(configDirectory, required(config, "sslRootCert")).toString());
        }
        return new FullPostgres(database, configDirectory.toAbsolutePath().normalize(), secret, options);
    }

    void prepare(RuntimeInstaller.Installation candidate) throws SQLException {
        var expected = Deployment.from(candidate);
        var migrations = migrations();
        var prepared = new Prepared(expected, migrationReceipt(migrations));
        try (var connection = connect()) {
            // The second preparer must see the schema committed by the first after obtaining the lock.
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            try {
                try (var statement = connection.createStatement()) {
                    statement.execute("SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='15s'");
                    // Separate bigint lock key space from the runtime's transaction and work-lease locks.
                    statement.execute("SELECT pg_catalog.pg_advisory_xact_lock(" + SCHEMA_LOCK + "::bigint)");
                }
                requireDedicatedDatabase(connection);
                if (hasSchema(connection)) {
                    advanceDiagnostics(connection, expected, migrations);
                } else {
                    createSchema(connection, expected, migrations);
                }
                requirePrepared(connection, prepared);
                connection.commit();
            } catch (SQLException | InstallRejected failure) {
                rollback(connection);
                throw failure;
            }
        } catch (SQLException unavailable) {
            throw new InstallRejected("FULL_POSTGRES_BOOTSTRAP_FAILED", "Full PostgreSQL preparation failed");
        }
        checkedDeployment = prepared;
    }

    void check(RuntimeInstaller.Installation candidate) throws SQLException {
        var expected = Deployment.from(candidate);
        var prepared = new Prepared(expected, migrationReceipt(migrations()));
        try (var connection = connect()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try {
                requireDedicatedDatabase(connection);
                requirePrepared(connection, prepared);
                connection.commit();
            } catch (SQLException | InstallRejected failure) {
                rollback(connection);
                throw failure;
            }
        } catch (SQLException unavailable) {
            throw checkFailed();
        }
        checkedDeployment = prepared;
    }

    Connection open() throws SQLException {
        var expected = checkedDeployment;
        if (expected == null) throw unprepared();
        var connection = connect();
        try {
            // Recheck the database identity on new connections, including after a DNS or secret rotation.
            requireDeployment(connection, expected);
            return connection;
        } catch (SQLException | InstallRejected failure) {
            close(connection);
            if (failure instanceof InstallRejected rejected) throw rejected;
            throw checkFailed();
        }
    }

    Connection openSnapshotSource(RuntimeInstaller.Installation candidate) throws SQLException {
        var expected = new Prepared(Deployment.from(candidate), migrationReceipt(migrations()));
        var connection = connect();
        try {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            requireDedicatedDatabase(connection);
            requirePrepared(connection, expected);
            return connection;
        } catch (SQLException | RuntimeException failure) {
            close(connection);
            throw failure;
        }
    }

    Connection openEmptySnapshotTarget(String sourceDatabase) throws SQLException {
        if (database.equals(sourceDatabase)) throw sameSnapshotDatabase();
        var connection = connect();
        try {
            if (databaseIdentity(connection).name().equals(sourceDatabase)) throw sameSnapshotDatabase();
            // Hold the installation lock through pg_restore and the final candidate verification.
            try (var lock = connection.prepareStatement("SELECT pg_catalog.pg_try_advisory_lock(?)")) {
                lock.setLong(1, SCHEMA_LOCK);
                try (var result = lock.executeQuery()) {
                    if (!result.next() || !result.getBoolean(1)) {
                        throw new InstallRejected("FULL_SNAPSHOT_TARGET_BUSY", "The target database is already being prepared");
                    }
                }
            }
            requireDedicatedDatabase(connection);
            if (hasSchema(connection)) {
                throw new InstallRejected("FULL_SNAPSHOT_TARGET_OCCUPIED", "Restoration requires an empty candidate database");
            }
            return connection;
        } catch (SQLException | RuntimeException failure) {
            close(connection);
            throw failure;
        }
    }

    void markUpgradeTarget(Connection connection) throws SQLException {
        // A restored candidate cannot start under either release until the target binding commits.
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA agent_runtime_upgrade_pending");
        }
    }

    void rebindUpgradeTarget(Connection connection, RuntimeInstaller.Installation previous,
                             RuntimeInstaller.Installation next) throws SQLException {
        connection.setAutoCommit(false);
        try {
            var migrationReceipt = migrationReceipt(migrations());
            requirePrepared(connection, new Prepared(Deployment.from(previous), migrationReceipt));
            requireSettledForUpgrade(connection);
            try (var update = connection.prepareStatement("""
                    UPDATE agent_runtime.full_deployment SET release_id=?,content_digest=?,archive_sha256=?
                    WHERE singleton AND tenant=? AND app_code=? AND release_id=?
                    """)) {
                update.setString(1, next.releaseId());
                update.setString(2, next.contentDigest());
                update.setString(3, next.archiveSha256());
                update.setString(4, previous.tenant());
                update.setString(5, previous.appCode());
                update.setString(6, previous.releaseId());
                if (update.executeUpdate() != 1) throw incompatible();
            }
            try (var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA agent_runtime_upgrade_pending");
            }
            verifyRestoredSnapshot(connection, next);
            connection.commit();
        } catch (SQLException | RuntimeException failure) {
            rollback(connection);
            throw failure;
        }
    }

    private static void requireSettledForUpgrade(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SELECT EXISTS(
                    SELECT 1 FROM agent_runtime.full_task WHERE state NOT IN ('SUCCEEDED','FAILED')
                    UNION ALL SELECT 1 FROM agent_runtime.runtime_turn WHERE status='RUNNING'
                    UNION ALL SELECT 1 FROM agent_runtime.full_write_attempt WHERE state IN ('DISPATCHED','UNKNOWN')
                )
                """)) {
            if (!rows.next() || rows.getBoolean(1)) {
                throw new InstallRejected("FULL_UPGRADE_STATE_UNSETTLED", "Reconcile the source writes and drain runs before backing up");
            }
        }
    }

    void verifyRestoredSnapshot(Connection connection, RuntimeInstaller.Installation candidate) throws SQLException {
        requireDedicatedDatabase(connection);
        requirePrepared(connection, new Prepared(Deployment.from(candidate), migrationReceipt(migrations())));
    }

    record DatabaseIdentity(String name, long oid, String serverAddress) {}

    static DatabaseIdentity databaseIdentity(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("""
                SELECT datname,oid::bigint,pg_catalog.host(pg_catalog.inet_server_addr())
                FROM pg_catalog.pg_database WHERE datname=pg_catalog.current_database()
                """)) {
            if (!result.next() || result.getString(3) == null) throw new SQLException("Cannot determine snapshot database identity");
            return new DatabaseIdentity(result.getString(1), result.getLong(2), result.getString(3));
        }
    }

    Process startSnapshotProcess(ProcessBuilder builder, DatabaseIdentity identity) throws IOException {
        if (!database.equals(identity.name())) throw incompatible();
        var environment = builder.environment();
        environment.keySet().removeIf(key -> key.toUpperCase(Locale.ROOT).startsWith("PG"));
        environment.put("PGHOST", PGProperty.PG_HOST.get(connectionOptions));
        // Reuse the verified socket address while preserving the configured TLS verification name.
        environment.put("PGHOSTADDR", identity.serverAddress());
        environment.put("PGPORT", PGProperty.PG_PORT.get(connectionOptions));
        environment.put("PGDATABASE", database);
        environment.put("PGUSER", PGProperty.USER.get(connectionOptions));
        environment.put("PGSSLMODE", PGProperty.SSL_MODE.get(connectionOptions));
        environment.put("PGGSSENCMODE", "disable");
        environment.put("PGCONNECT_TIMEOUT", PGProperty.CONNECT_TIMEOUT.get(connectionOptions));
        environment.put("PGAPPNAME", "agent-standalone-full-snapshot");
        String root = PGProperty.SSL_ROOT_CERT.get(connectionOptions);
        if (root != null) environment.put("PGSSLROOTCERT", root);
        environment.put("PGPASSWORD", LocalSecret.read(secretReference, configDirectory, "FULL_POSTGRES_SECRET_UNAVAILABLE"));
        try {
            return builder.start();
        } finally {
            environment.remove("PGPASSWORD");
        }
    }

    private static InstallRejected sameSnapshotDatabase() {
        return new InstallRejected("FULL_SNAPSHOT_SAME_DATABASE", "Restore into a different dedicated database");
    }

    private Connection connect() {
        var options = new Properties();
        options.putAll(connectionOptions);
        PGProperty.PASSWORD.set(options, LocalSecret.read(secretReference, configDirectory,
                "FULL_POSTGRES_SECRET_UNAVAILABLE"));
        Connection connection = null;
        try {
            connection = DRIVER.connect("jdbc:postgresql:" + database, options);
            if (connection.getMetaData().getDatabaseMajorVersion() != 16) {
                throw new InstallRejected("FULL_POSTGRES_VERSION_UNSUPPORTED", "Full runtime requires PostgreSQL 16");
            }
            try (var statement = connection.createStatement(); var status = statement.executeQuery("""
                    SELECT pg_catalog.pg_is_in_recovery(), pg_catalog.current_setting('default_transaction_read_only')::boolean
                    """)) {
                if (!status.next() || status.getBoolean(1) || status.getBoolean(2)) {
                    throw new InstallRejected("FULL_POSTGRES_READ_ONLY", "Full runtime requires a writable PostgreSQL primary");
                }
            }
            return connection;
        } catch (InstallRejected refused) {
            if (connection != null) close(connection);
            throw refused;
        } catch (SQLException unavailable) {
            if (connection != null) close(connection);
            // Driver causes can include connection details. Only the stable rejection crosses this boundary.
            throw new InstallRejected("FULL_POSTGRES_CONNECTION_FAILED", "Full PostgreSQL connection failed");
        } finally {
            options.remove(PGProperty.PASSWORD.getName());
        }
    }

    private static void createSchema(Connection connection, Deployment owner, List<Migration> migrations)
            throws SQLException {
        // Schema changes and their receipts share one transaction. A database receipt cannot activate a Bundle.
        for (var migration : migrations) applyMigration(connection, migration);
        try (var insert = connection.prepareStatement("""
                INSERT INTO agent_runtime.full_deployment (tenant, app_code, release_id, content_digest, archive_sha256)
                VALUES (?, ?, ?, ?, ?)
                """)) {
            insert.setString(1, owner.tenant());
            insert.setString(2, owner.appCode());
            insert.setString(3, owner.releaseId());
            insert.setString(4, owner.contentDigest());
            insert.setString(5, owner.archiveSha256());
            insert.executeUpdate();
        }
    }

    private static void advanceDiagnostics(Connection connection, Deployment deployment, List<Migration> migrations)
            throws SQLException {
        if (tableCount(connection, DIAGNOSTIC_TABLES) != 0) return;
        if (tableCount(connection, V4_TABLES) != V4_TABLES.size()) throw incompatible();
        // Match all four recorded checksums and the exact signed deployment before running the additive migration.
        requireDeployment(connection, new Prepared(deployment, migrationReceipt(migrations.subList(0, 4))));
        applyMigration(connection, migrations.get(4));
    }

    private static void applyMigration(Connection connection, Migration migration) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(migration.sql());
        }
        try (var insert = connection.prepareStatement("""
                INSERT INTO agent_runtime.full_schema_migration (version, checksum) VALUES (?, ?)
                """)) {
            insert.setInt(1, migration.version());
            insert.setString(2, migration.checksum());
            insert.executeUpdate();
        }
    }

    private static boolean hasSchema(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("""
                SELECT EXISTS(SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname='agent_runtime')
                """)) {
            return result.next() && result.getBoolean(1);
        }
    }

    private static void requireDedicatedDatabase(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_namespace
                    WHERE nspname NOT IN ('pg_catalog', 'information_schema', 'pg_toast', 'public', 'agent_runtime')
                      AND left(nspname, 8) <> 'pg_temp_' AND left(nspname, 14) <> 'pg_toast_temp_'
                    UNION ALL
                    SELECT 1 FROM pg_catalog.pg_depend d JOIN pg_catalog.pg_namespace n ON n.oid=d.refobjid
                    WHERE d.refclassid='pg_catalog.pg_namespace'::pg_catalog.regclass AND n.nspname='public'
                )
                """)) {
            if (!result.next() || result.getBoolean(1)) {
                throw new InstallRejected("FULL_POSTGRES_NOT_DEDICATED", "Full runtime requires a dedicated database");
            }
        }
    }

    private static void requirePrepared(Connection connection, Prepared prepared) throws SQLException {
        if (!hasSchema(connection)) throw unprepared();
        if (tableCount(connection, V4_TABLES) != V4_TABLES.size()
                || tableCount(connection, DIAGNOSTIC_TABLES) != DIAGNOSTIC_TABLES.size()) throw incompatible();
        requireDeployment(connection, prepared);
    }

    private static int tableCount(Connection connection, List<String> tables) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT count(*) FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname='agent_runtime' AND c.relkind IN ('r', 'p') AND c.relname::text=ANY(?)
                """)) {
            query.setArray(1, connection.createArrayOf("text", tables.toArray(String[]::new)));
            try (var result = query.executeQuery()) {
                if (!result.next()) throw incompatible();
                return result.getInt(1);
            }
        }
    }

    private static void requireDeployment(Connection connection, Prepared prepared) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("""
                SELECT tenant, app_code, release_id, content_digest, archive_sha256,
                    (SELECT pg_catalog.string_agg(version::text || ':' || checksum, ',' ORDER BY version)
                     FROM agent_runtime.full_schema_migration) AS migration_receipt
                FROM agent_runtime.full_deployment WHERE singleton
                """)) {
            if (!result.next() || !prepared.migrationReceipt().equals(result.getString(6))) throw incompatible();
            var expected = prepared.deployment();
            if (!expected.tenant().equals(result.getString(1)) || !expected.appCode().equals(result.getString(2))) {
                throw new InstallRejected("FULL_POSTGRES_SCOPE_MISMATCH", "The database belongs to another deployment");
            }
            if (!expected.releaseId().equals(result.getString(3)) || !expected.contentDigest().equals(result.getString(4))
                    || !Objects.equals(expected.archiveSha256(), result.getString(5))) {
                throw new InstallRejected("FULL_POSTGRES_RELEASE_MISMATCH", "The database belongs to another release");
            }
            if (result.next()) throw incompatible();
        } catch (SQLException unavailable) {
            if (unknownSchemaStructure(unavailable)) throw incompatible();
            throw unavailable;
        }
    }

    private static List<Migration> migrations() {
        var migrations = new ArrayList<Migration>();
        for (String file : MIGRATION_FILES) {
            try (var input = FullPostgres.class.getResourceAsStream(RESOURCE_DIR + file)) {
                if (input == null) throw new IOException("Missing bundled SQL");
                byte[] bytes = input.readAllBytes();
                String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                migrations.add(new Migration(migrations.size() + 1, new String(bytes, StandardCharsets.UTF_8), checksum));
            } catch (IOException | NoSuchAlgorithmException unavailable) {
                throw new InstallRejected("FULL_POSTGRES_MIGRATION_UNAVAILABLE", "Full PostgreSQL migration resources are unavailable");
            }
        }
        return migrations;
    }

    private static String migrationReceipt(List<Migration> migrations) {
        return migrations.stream().map(migration -> migration.version() + ":" + migration.checksum())
                .collect(Collectors.joining(","));
    }

    private static boolean unknownSchemaStructure(SQLException error) {
        return "42P01".equals(error.getSQLState()) || "42703".equals(error.getSQLState())
                || "42804".equals(error.getSQLState());
    }

    private static String required(JsonNode object, String field) {
        var value = object.path(field);
        if (!value.isTextual() || value.textValue().isBlank()
                || value.textValue().codePoints().anyMatch(Character::isISOControl)) throw invalidConfiguration();
        return value.textValue();
    }

    private static Path path(Path directory, String value) {
        try {
            return directory.resolve(value).toAbsolutePath().normalize();
        } catch (IllegalArgumentException invalid) {
            throw invalidConfiguration();
        }
    }

    private static String host(String value) {
        if (value.length() <= 253 && value.matches(DNS_LABEL + "(?:\\." + DNS_LABEL + ")*")) return value;
        String literal = value.startsWith("[") && value.endsWith("]") ? value.substring(1, value.length() - 1) : value;
        if (!literal.contains(":") || !literal.matches("[0-9a-fA-F:.]{2,45}")) throw invalidConfiguration();
        try {
            // Brackets make this a numeric IPv6 parse, including the invalid-literal case, with no DNS lookup.
            InetAddress.getByName("[" + literal + "]");
            return literal;
        } catch (UnknownHostException invalid) {
            throw invalidConfiguration();
        }
    }

    private static void rollback(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException unavailable) {
            // Closing a disconnected session discards its uncommitted work on the server.
        }
    }

    private static void close(Connection connection) {
        try {
            connection.close();
        } catch (SQLException unavailable) {
            // Keep diagnostics independent of server and driver connection strings.
        }
    }

    private static InstallRejected invalidConfiguration() {
        return new InstallRejected("FULL_POSTGRES_CONFIG_INVALID", "Invalid full PostgreSQL settings");
    }

    private static InstallRejected unprepared() {
        return new InstallRejected("FULL_POSTGRES_SCHEMA_UNPREPARED", "Prepare the full PostgreSQL schema before use");
    }

    private static InstallRejected incompatible() {
        return new InstallRejected("FULL_POSTGRES_SCHEMA_INCOMPATIBLE", "Full PostgreSQL schema needs an explicit migration");
    }

    private static InstallRejected checkFailed() {
        return new InstallRejected("FULL_POSTGRES_CHECK_FAILED", "Full PostgreSQL verification failed");
    }

    private record Migration(int version, String sql, String checksum) {}

    private record Prepared(Deployment deployment, String migrationReceipt) {}

    private record Deployment(String tenant, String appCode, String releaseId, String contentDigest, String archiveSha256) {
        static Deployment from(RuntimeInstaller.Installation candidate) {
            if (candidate == null || !"full".equals(candidate.profile()) || candidate.trustVersion() < 1
                    || candidate.tenant() == null || candidate.tenant().isBlank()
                    || candidate.appCode() == null || candidate.appCode().isBlank()
                    || !digest(candidate.releaseId()) || !digest(candidate.contentDigest())
                    || (candidate.archive() ? !digest(candidate.archiveSha256()) : candidate.archiveSha256() != null)) {
                throw new InstallRejected("FULL_POSTGRES_CANDIDATE_INVALID", "A verified full release is required");
            }
            return new Deployment(candidate.tenant(), candidate.appCode(), candidate.releaseId(),
                    candidate.contentDigest(), candidate.archiveSha256());
        }

        private static boolean digest(String value) {
            return value != null && value.matches("sha256:[0-9a-f]{64}");
        }
    }
}
