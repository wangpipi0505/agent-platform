package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "AGENT_FULL_PG_TEST", matches = "true")
class FullPostgresTest {
    private static final String TEST_USER = "postgres";
    private static final RuntimeInstaller.Installation RELEASE = installation("fixture", "app", "a");
    private static final String NAMESPACE = "SELECT EXISTS(SELECT 1 FROM pg_namespace WHERE nspname='agent_runtime')";

    @TempDir Path temporary;
    private String database;
    private int port;
    private String password;

    @BeforeEach
    void createDatabase() throws Exception {
        port = Integer.parseInt(requiredEnv("AGENT_FULL_PG_TEST_PORT"));
        password = requiredEnv("AGENT_FULL_PG_TEST_PASSWORD");
        Files.writeString(temporary.resolve("pg.secret"), password);
        database = "ap_full_fixture_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = raw("postgres"); var statement = connection.createStatement()) {
            assertEquals(16, connection.getMetaData().getDatabaseMajorVersion());
            statement.execute("CREATE DATABASE " + database);
        }
    }

    @AfterEach
    void dropDatabase() throws Exception {
        if (database == null) return;
        try (var connection = raw("postgres"); var statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + database);
        }
    }

    @Test
    void firstPreparationIsIdempotentAndCheckOpensScopedWritableConnections() throws Exception {
        var db = postgres();
        assertEquals("FULL_POSTGRES_SCHEMA_UNPREPARED", assertThrows(InstallRejected.class, () -> db.check(RELEASE)).code());
        assertFalse(schemaExists());
        db.prepare(RELEASE);
        db.prepare(RELEASE);
        assertEquals(List.of(1, 2, 3, 4, 5), versions());
        var independent = postgres();
        independent.check(RELEASE);
        try (var connection = independent.open(); var statement = connection.createStatement();
                var result = statement.executeQuery("select current_schema(), current_setting('transaction_read_only')")) {
            assertTrue(result.next());
            assertEquals("agent_runtime", result.getString(1));
            assertEquals("off", result.getString(2));
        }
        assertEquals(1L, scalar("SELECT count(*) FROM agent_runtime.full_deployment"));
    }

    @Test
    void rejectsDifferentTenantAppReleaseOrDeliveryWithoutChangingInstalledScope() throws Exception {
        var db = postgres();
        db.prepare(RELEASE);
        assertEquals("FULL_POSTGRES_SCOPE_MISMATCH", assertThrows(InstallRejected.class,
                () -> db.prepare(installation("other-tenant", "app", "a"))).code());
        assertEquals("FULL_POSTGRES_SCOPE_MISMATCH", assertThrows(InstallRejected.class,
                () -> db.prepare(installation("fixture", "second-app", "a"))).code());
        assertEquals("FULL_POSTGRES_RELEASE_MISMATCH", assertThrows(InstallRejected.class,
                () -> db.prepare(installation("fixture", "app", "d"))).code());
        var otherArchive = new RuntimeInstaller.Installation(RELEASE.tenant(), RELEASE.appCode(), RELEASE.releaseId(),
                RELEASE.contentDigest(), digest("d"), RELEASE.profile(), 2, true);
        assertEquals("FULL_POSTGRES_RELEASE_MISMATCH", assertThrows(InstallRejected.class,
                () -> postgres().check(otherArchive)).code());
        assertEquals(RELEASE.releaseId(), scalar("SELECT release_id FROM agent_runtime.full_deployment"));
        assertEquals(List.of(1, 2, 3, 4, 5), versions());
        execute("UPDATE agent_runtime.full_deployment SET release_id='" + digest("e") + "'");
        assertEquals("FULL_POSTGRES_RELEASE_MISMATCH", assertThrows(InstallRejected.class, db::open).code());
    }

    @Test
    void foreignSchemasAndPublicPersistentObjectsBlockPreparation() throws Exception {
        execute("CREATE SCHEMA other_service");
        assertEquals("FULL_POSTGRES_NOT_DEDICATED", assertThrows(InstallRejected.class,
                () -> postgres().prepare(RELEASE)).code());
        assertFalse(schemaExists());
        execute("DROP SCHEMA other_service");
        execute("CREATE TABLE public.other_service(id bigint); INSERT INTO public.other_service VALUES (7)");
        assertEquals("FULL_POSTGRES_NOT_DEDICATED", assertThrows(InstallRejected.class,
                () -> postgres().prepare(RELEASE)).code());
        assertFalse(schemaExists());
        assertEquals(7L, scalar("SELECT id FROM public.other_service"));
    }

    @Test
    void oldAndPartiallyPreparedSchemasAreNotAdvanced() throws Exception {
        execute("CREATE SCHEMA agent_runtime; CREATE TABLE agent_runtime.legacy_marker(id bigint);"
                + " INSERT INTO agent_runtime.legacy_marker VALUES (7)");
        var db = postgres();
        assertEquals("FULL_POSTGRES_SCHEMA_INCOMPATIBLE", assertThrows(InstallRejected.class,
                () -> db.prepare(RELEASE)).code());
        assertEquals("FULL_POSTGRES_SCHEMA_INCOMPATIBLE", assertThrows(InstallRejected.class,
                () -> db.check(RELEASE)).code());
        assertEquals(7L, scalar("SELECT id FROM agent_runtime.legacy_marker"));
        assertNull(scalar("SELECT to_regclass('agent_runtime.full_deployment')"));
    }

    @Test
    void exactV4DeploymentReceivesOnlyTheAdditiveDiagnosticsMigration() throws Exception {
        var db = postgres();
        db.prepare(RELEASE);
        execute("DROP TABLE agent_runtime.diagnostic_run, agent_runtime.diagnostic_export_audit, agent_runtime.diagnostic_scope");
        execute("DELETE FROM agent_runtime.full_schema_migration WHERE version=5");
        assertEquals(List.of(1, 2, 3, 4), versions());
        assertEquals("FULL_POSTGRES_SCHEMA_INCOMPATIBLE", assertThrows(InstallRejected.class, () -> db.check(RELEASE)).code());
        assertEquals("FULL_POSTGRES_RELEASE_MISMATCH", assertThrows(InstallRejected.class,
                () -> db.prepare(installation("fixture", "app", "d"))).code());
        assertNull(scalar("SELECT to_regclass('agent_runtime.diagnostic_run')"));
        db.prepare(RELEASE);
        assertEquals(RELEASE.releaseId(), scalar("SELECT release_id FROM agent_runtime.full_deployment"));
        assertEquals(List.of(1, 2, 3, 4, 5), versions());
        db.check(RELEASE);
    }

    @Test
    void missingVersionOrMismatchedChecksumFailsClosed() throws Exception {
        var db = postgres();
        db.prepare(RELEASE);
        execute("UPDATE agent_runtime.full_schema_migration SET checksum='" + "a".repeat(64)
                + "' WHERE version=2");
        assertEquals("FULL_POSTGRES_SCHEMA_INCOMPATIBLE", assertThrows(InstallRejected.class,
                () -> db.check(RELEASE)).code());
        assertEquals("FULL_POSTGRES_SCHEMA_INCOMPATIBLE", assertThrows(InstallRejected.class, db::open).code());
        execute("DELETE FROM agent_runtime.full_schema_migration WHERE version=4");
        assertEquals("FULL_POSTGRES_SCHEMA_INCOMPATIBLE", assertThrows(InstallRejected.class,
                () -> db.prepare(RELEASE)).code());
        assertEquals(List.of(1, 2, 3, 5), versions());
    }

    @Test
    void serverFailureAfterDeploymentTableCreationRollsBackAllChanges() throws Exception {
        execute("""
                CREATE FUNCTION pg_catalog.full_pg_fixture_fail() RETURNS event_trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF pg_catalog.to_regclass('agent_runtime.full_deployment') IS NOT NULL THEN
                        RAISE EXCEPTION 'fixture simulated SQL detail';
                    END IF;
                END;
                $$;
                CREATE EVENT TRIGGER full_pg_fixture_fail ON ddl_command_start WHEN TAG IN ('CREATE TABLE')
                    EXECUTE FUNCTION pg_catalog.full_pg_fixture_fail();
                """);
        var failure = assertThrows(InstallRejected.class, () -> postgres().prepare(RELEASE));
        assertEquals("FULL_POSTGRES_BOOTSTRAP_FAILED", failure.code());
        assertNull(failure.getCause());
        assertFalse(failure.getMessage().contains("fixture simulated SQL detail"));
        assertFalse(schemaExists());
        execute("DROP EVENT TRIGGER full_pg_fixture_fail; DROP FUNCTION pg_catalog.full_pg_fixture_fail()");
        postgres().prepare(RELEASE);
        assertEquals(List.of(1, 2, 3, 4, 5), versions());
    }

    @Test
    void twoPrepareProcessesSerializeAndShareOneDeploymentRecord() throws Exception {
        configureDatabase("SET default_transaction_isolation = 'repeatable read'");
        var first = postgres();
        var second = postgres();
        var begin = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = workers.submit(() -> { begin.await(); first.prepare(RELEASE); return null; });
            var b = workers.submit(() -> { begin.await(); second.prepare(RELEASE); return null; });
            begin.countDown();
            a.get(30, TimeUnit.SECONDS);
            b.get(30, TimeUnit.SECONDS);
        }
        assertEquals(1L, scalar("SELECT count(*) FROM agent_runtime.full_deployment"));
        assertEquals(List.of(1, 2, 3, 4, 5), versions());
    }

    @Test
    void readOnlyServerSettingsDoNotPrepareOrOpenRuntimeState() throws Exception {
        configureDatabase("SET default_transaction_read_only = on");
        assertEquals("FULL_POSTGRES_READ_ONLY", assertThrows(InstallRejected.class,
                () -> postgres().prepare(RELEASE)).code());
        assertFalse(schemaExists());
        configureDatabase("RESET default_transaction_read_only");
        var database = postgres();
        database.prepare(RELEASE);
        configureDatabase("SET default_transaction_read_only = on");
        assertEquals("FULL_POSTGRES_READ_ONLY", assertThrows(InstallRejected.class, database::open).code());
    }

    @Test
    void verifyFullChecksServerCertificateAndHostnameOnRealPostgres() throws Exception {
        String ca = requiredEnv("AGENT_FULL_PG_TEST_CA");
        var verified = settings().put("host", "localhost").put("sslMode", "verify-full").put("sslRootCert", ca);
        var trusted = FullPostgres.read(verified, temporary);
        trusted.prepare(RELEASE);
        try (var connection = trusted.open(); var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()")) {
            assertTrue(result.next());
            assertTrue(result.getBoolean(1));
        }
        var wrongHostname = FullPostgres.read(verified.deepCopy().put("host", "127.0.0.1"), temporary);
        var failure = assertThrows(InstallRejected.class, () -> wrongHostname.prepare(RELEASE));
        assertEquals("FULL_POSTGRES_CONNECTION_FAILED", failure.code());
        assertFalse(failure.getMessage().contains("127.0.0.1"));
        assertNull(failure.getCause());
        var missingCa = FullPostgres.read(verified.deepCopy().put("sslRootCert", "missing-ca.pem"), temporary);
        assertEquals("FULL_POSTGRES_CONNECTION_FAILED", assertThrows(InstallRejected.class,
                () -> missingCa.check(RELEASE)).code());
        assertEquals(List.of(1, 2, 3, 4, 5), versions());
    }

    private FullPostgres postgres() {
        return FullPostgres.read(settings(), temporary);
    }

    private ObjectNode settings() {
        return new ObjectMapper().createObjectNode().put("host", "127.0.0.1").put("port", port)
                .put("database", database).put("user", TEST_USER).put("sslMode", "disable")
                .put("secretRef", "file:pg.secret");
    }

    private Connection raw(String db) throws SQLException {
        var properties = new Properties();
        properties.setProperty("user", TEST_USER);
        properties.setProperty("password", password);
        properties.setProperty("sslmode", "disable");
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/" + db, properties);
    }

    private boolean schemaExists() throws SQLException {
        return Boolean.TRUE.equals(scalar(NAMESPACE));
    }

    private List<Integer> versions() throws SQLException {
        try (var connection = raw(database); var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT version FROM agent_runtime.full_schema_migration ORDER BY version")) {
            var versions = new ArrayList<Integer>();
            while (result.next()) versions.add(result.getInt(1));
            return versions;
        }
    }

    private Object scalar(String sql) throws SQLException {
        try (var connection = raw(database); var statement = connection.createStatement();
                var result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getObject(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (var connection = raw(database); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private void configureDatabase(String action) throws SQLException {
        try (var connection = raw("postgres"); var statement = connection.createStatement()) {
            statement.execute("ALTER DATABASE " + database + " " + action);
        }
    }

    private static RuntimeInstaller.Installation installation(String tenant, String app, String release) {
        return new RuntimeInstaller.Installation(tenant, app, digest(release), digest("b"), digest("c"), "full", 1, true);
    }

    private static String digest(String digit) {
        return "sha256:" + digit.repeat(64);
    }

    private static String requiredEnv(String key) {
        return Objects.requireNonNull(System.getenv(key), "Missing isolated PostgreSQL setting " + key);
    }
}
