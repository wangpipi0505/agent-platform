package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleRejectedException;
import cn.agentplatform.bundle.BundleWriter;
import cn.agentplatform.bundle.ReleaseTrust;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "AGENT_FULL_SNAPSHOT_TEST", matches = "local-pg16-55498")
final class FullPostgresSnapshotTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Path PG_BIN = Path.of("/usr/libexec/postgresql16");
    private static final String SHA = "sha256:" + "1".repeat(64);
    @TempDir Path work;
    private KeyPair root;
    private KeyPair publisher;
    private Path rootFile;
    private RuntimeInstaller installer;
    private ReleaseTrust releaseTrust;

    @BeforeEach
    void initializeSignedSource() throws Exception {
        root = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        rootFile = Files.writeString(work.resolve("root.pub"), Base64.getEncoder().encodeToString(root.getPublic().getEncoded()));
        installer = installer("snapshot-tenant");
        releaseTrust = publishTrust(installer, 1, "ACTIVE");
        Files.writeString(work.resolve("postgres.secret"), System.getenv("AGENT_FULL_SNAPSHOT_TEST_PASSWORD"));
    }

    @Test
    void exportsOneConsistentSnapshotAndRestoresPendingApprovedDispatchedAndUnknownFacts() throws Exception {
        var handoff = bundle(1);
        var source = database("snap_source_");
        var target = database("snap_restored_");
        source.postgres().prepare(installation(handoff));
        seedState(source.database(), handoff.releaseId());
        var original = facts(source.database());
        FullPostgresSnapshot.Backup backup;
        try (var openTransaction = connect(source.database())) {
            openTransaction.setAutoCommit(false);
            try (var statement = openTransaction.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO agent_runtime.runtime_session VALUES ('late','snapshot-tenant','snap-app','user',1,2)
                        """);
            }
            backup = FullPostgresSnapshot.backup(installer, handoff, source.postgres(), PG_BIN, work.resolve("dump"));
            openTransaction.commit();
        }
        assertEquals(ConfirmedWrites.digest(Files.readAllBytes(backup.directory().resolve("snapshot.json"))),
                backup.receiptSha256());
        assertEquals(source.database(), backup.receipt().sourceDatabase());
        assertEquals(handoff.releaseId(), backup.receipt().releaseId());
        rejected("FULL_SNAPSHOT_SAME_DATABASE", () -> FullPostgresSnapshot.restoreCandidate(installer, handoff,
                source.postgres(), PG_BIN, backup.directory(), backup.receiptSha256()));
        var restored = FullPostgresSnapshot.restoreCandidate(installer, handoff, target.postgres(), PG_BIN,
                backup.directory(), backup.receiptSha256());
        assertEquals(target.database(), restored.database());
        assertNotEquals(source.database(), restored.database());
        assertEquals(handoff.releaseId(), restored.installation().releaseId());
        assertEquals(original, facts(restored.database()));
        assertEquals(1, count(restored.database(), "SELECT count(*) FROM agent_runtime.full_write_attempt WHERE state='UNKNOWN'"));
        assertEquals(1, count(restored.database(), "SELECT count(*) FROM agent_runtime.full_write_attempt WHERE state='DISPATCHED'"));
        assertEquals(1, count(restored.database(), "SELECT count(*) FROM agent_runtime.full_write_approval WHERE state='APPROVED' AND expires_at>clock_timestamp()"));
        assertEquals(1, count(restored.database(), "SELECT count(*) FROM agent_runtime.full_write_approval WHERE state='PENDING' AND expires_at>clock_timestamp()"));
        assertEquals(2, count(source.database(), "SELECT count(*) FROM agent_runtime.runtime_session"));
        assertEquals(1, count(restored.database(), "SELECT count(*) FROM agent_runtime.runtime_session"));
        rejected("FULL_SNAPSHOT_TARGET_OCCUPIED", () -> FullPostgresSnapshot.restoreCandidate(installer, handoff,
                target.postgres(), PG_BIN, backup.directory(), backup.receiptSha256()));
        assertEquals(original, facts(restored.database()));
    }

    @Test
    void rejectsDifferentScopeReleaseCorruptionAndRevokedTrustBeforeLoadingTheCandidate() throws Exception {
        var handoff = bundle(1);
        var anotherRelease = bundle(2);
        var source = database("snap_source_");
        source.postgres().prepare(installation(handoff));
        var target = database("snap_refused_");
        var backup = FullPostgresSnapshot.backup(installer, handoff, source.postgres(), PG_BIN, work.resolve("dump"));
        var otherTenant = installer("different-tenant");
        publishTrust(otherTenant, 1, "ACTIVE");
        rejected("FULL_SNAPSHOT_SCOPE_MISMATCH", () -> FullPostgresSnapshot.restoreCandidate(otherTenant, handoff,
                target.postgres(), PG_BIN, backup.directory(), backup.receiptSha256()));
        rejected("FULL_SNAPSHOT_RELEASE_MISMATCH", () -> FullPostgresSnapshot.restoreCandidate(installer, anotherRelease,
                target.postgres(), PG_BIN, backup.directory(), backup.receiptSha256()));
        rejected("FULL_SNAPSHOT_RECEIPT_INVALID", () -> FullPostgresSnapshot.restoreCandidate(installer, handoff,
                target.postgres(), PG_BIN, backup.directory(), SHA));
        try (var archive = new RandomAccessFile(backup.directory().resolve("database.dump").toFile(), "rw")) {
            long position = archive.length() / 2;
            archive.seek(position);
            int value = archive.readUnsignedByte();
            archive.seek(position);
            archive.writeByte(value ^ 1);
        }
        rejected("FULL_SNAPSHOT_ARCHIVE_INVALID", () -> FullPostgresSnapshot.restoreCandidate(installer, handoff,
                target.postgres(), PG_BIN, backup.directory(), backup.receiptSha256()));
        publishTrust(installer, 2, "REVOKED");
        assertEquals("RELEASE_KEY_REVOKED", assertThrows(BundleRejectedException.class, () ->
                FullPostgresSnapshot.restoreCandidate(installer, handoff, target.postgres(), PG_BIN, backup.directory(),
                        backup.receiptSha256())).code());
        assertFalse(hasRestoredSchema(target.database()));
    }

    @Test
    void failedNativeRestoreRollsBackAndCanBeRetriedIntoTheStillEmptyCandidate() throws Exception {
        var handoff = bundle(1);
        var source = database("snap_source_");
        var target = database("snap_retry_");
        source.postgres().prepare(installation(handoff));
        var backup = FullPostgresSnapshot.backup(installer, handoff, source.postgres(), PG_BIN, work.resolve("dump"));
        execute(target.database(), """
                CREATE FUNCTION pg_catalog.fixture_stop_restore() RETURNS event_trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF pg_catalog.to_regclass('agent_runtime.runtime_task') IS NOT NULL THEN
                    RAISE EXCEPTION 'fixture interrupts the restore after partial DDL';
                  END IF;
                END;
                $$;
                CREATE EVENT TRIGGER fixture_stop_restore ON ddl_command_end EXECUTE FUNCTION pg_catalog.fixture_stop_restore();
                """);
        rejected("FULL_SNAPSHOT_RESTORE_FAILED", () -> FullPostgresSnapshot.restoreCandidate(installer, handoff,
                target.postgres(), PG_BIN, backup.directory(), backup.receiptSha256()));
        assertFalse(hasRestoredSchema(target.database()));
        execute(target.database(), "DROP EVENT TRIGGER fixture_stop_restore; DROP FUNCTION pg_catalog.fixture_stop_restore()");
        assertEquals(target.database(), FullPostgresSnapshot.restoreCandidate(installer, handoff, target.postgres(), PG_BIN,
                backup.directory(), backup.receiptSha256()).database());
        assertTrue(hasRestoredSchema(target.database()));
        assertTrue(hasRestoredSchema(source.database()));
    }

    @Test
    void crossReleaseCandidateKeepsTheSourceIntactAndCarriesSettledWriteFacts() throws Exception {
        var previous = bundle(1);
        var next = bundle(2);
        var source = database("snap_upgrade_source_");
        var denied = database("snap_upgrade_denied_");
        var target = database("snap_upgrade_target_");
        source.postgres().prepare(installation(previous));
        seedState(source.database(), previous.releaseId());
        var unsettled = FullPostgresSnapshot.backup(installer, previous, source.postgres(), PG_BIN, work.resolve("unsettled"));
        rejected("FULL_UPGRADE_SAME_RELEASE", () -> FullPostgresSnapshot.upgradeCandidate(installer, previous, previous,
                denied.postgres(), PG_BIN, unsettled.directory(), unsettled.receiptSha256()));
        assertFalse(hasRestoredSchema(denied.database()));
        rejected("FULL_UPGRADE_STATE_UNSETTLED", () -> FullPostgresSnapshot.upgradeCandidate(installer, previous, next,
                denied.postgres(), PG_BIN, unsettled.directory(), unsettled.receiptSha256()));
        rejected("FULL_POSTGRES_NOT_DEDICATED", () -> denied.postgres().check(installation(previous)));
        source.postgres().check(installation(previous));
        assertEquals(1, count(source.database(), "SELECT count(*) FROM agent_runtime.full_write_attempt WHERE state='UNKNOWN'"));

        execute(source.database(), """
                UPDATE agent_runtime.full_write_attempt SET state='APPLIED',settled_at=clock_timestamp();
                UPDATE agent_runtime.full_task SET state='SUCCEEDED',result='{}',owner=NULL,lease_until=NULL;
                """);
        String settledFacts = facts(source.database());
        var backup = FullPostgresSnapshot.backup(installer, previous, source.postgres(), PG_BIN, work.resolve("settled"));
        var result = FullPostgresSnapshot.upgradeCandidate(installer, previous, next, target.postgres(), PG_BIN,
                backup.directory(), backup.receiptSha256());
        assertEquals(next.releaseId(), result.installation().releaseId());
        assertEquals(target.database(), result.database());
        assertEquals(settledFacts, facts(target.database()));
        assertEquals(settledFacts, facts(source.database()));
        assertEquals(1, count(target.database(), "SELECT count(*) FROM agent_runtime.runtime_session"));
        assertEquals(2, count(target.database(), "SELECT count(*) FROM agent_runtime.full_write_attempt WHERE state='APPLIED'"));
        target.postgres().check(installation(next));
        source.postgres().check(installation(previous));
        rejected("FULL_POSTGRES_RELEASE_MISMATCH", () -> target.postgres().check(installation(previous)));
        rejected("FULL_POSTGRES_RELEASE_MISMATCH", () -> source.postgres().check(installation(next)));
    }

    private static void seedState(String database, String release) throws SQLException {
        try (var connection = connect(database)) {
            connection.setAutoCommit(false);
            try (var task = connection.prepareStatement("""
                    INSERT INTO agent_runtime.full_task
                      (task_id,release_id,user_key,request_id,input_digest,task_input,state,owner,generation,lease_until)
                    VALUES (?,?, 'user',?,?,'{}',?, ?,1,CASE WHEN ? THEN clock_timestamp()+interval '5 minutes' END)
                    """); var step = connection.prepareStatement("""
                    INSERT INTO agent_runtime.full_task_step (task_id,step_id,input_digest,kind,action_digest)
                    VALUES (?,'step',?,'WRITE',?)
                    """); var approval = connection.prepareStatement("""
                    INSERT INTO agent_runtime.full_write_approval (approval_id,task_id,step_id,generation,binding_digest,
                       action_digest,review_view,state,reviewer,reviewer_fingerprint,reviewed_at,created_at,expires_at,consumed_at)
                    VALUES (?,?,'step',1,?,?,'{}',?,CASE WHEN ? THEN 'reviewer' END,CASE WHEN ? THEN ? END,
                       CASE WHEN ? THEN clock_timestamp()-interval '2 minutes' END,
                       clock_timestamp()-interval '3 minutes', clock_timestamp()+interval '10 minutes',
                       CASE WHEN ? THEN clock_timestamp()-interval '1 minute' END)
                    """); var dispatch = connection.prepareStatement("""
                    INSERT INTO agent_runtime.full_write_attempt (dispatch_key,task_id,step_id,generation,
                      tool,tool_version,state,approval_id,dispatch_authorized_at)
                    VALUES (?,?,'step',1,'apply','1',?,?,clock_timestamp())
                    """)) {
                for (int index = 1; index <= 4; index++) {
                    String digit = Integer.toString(index);
                    String taskId = "task-" + digit.repeat(20);
                    String approvalId = "approval_" + digit.repeat(32);
                    boolean running = index != 3;
                    task.setString(1, taskId);
                    task.setString(2, release);
                    task.setString(3, "request-" + digit);
                    task.setString(4, SHA);
                    task.setString(5, running ? "RUNNING" : "AWAITING_RECONCILIATION");
                    task.setString(6, running ? "worker" : null);
                    task.setBoolean(7, running);
                    task.executeUpdate();
                    approval.setString(1, approvalId);
                    approval.setString(2, taskId);
                    approval.setString(3, SHA);
                    approval.setString(4, SHA);
                    approval.setString(5, index == 1 ? "PENDING" : index == 2 ? "APPROVED" : "CONSUMED");
                    approval.setBoolean(6, index > 1);
                    approval.setBoolean(7, index > 1);
                    approval.setString(8, SHA);
                    approval.setBoolean(9, index > 1);
                    approval.setBoolean(10, index > 2);
                    approval.executeUpdate();
                    if (index > 2) {
                        step.setString(1, taskId);
                        step.setString(2, SHA);
                        step.setString(3, SHA);
                        step.executeUpdate();
                        dispatch.setString(1, "full-write-" + digit.repeat(32));
                        dispatch.setString(2, taskId);
                        dispatch.setString(3, index == 3 ? "UNKNOWN" : "DISPATCHED");
                        dispatch.setString(4, approvalId);
                        dispatch.executeUpdate();
                    }
                }
            }
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO agent_runtime.runtime_session VALUES ('early','snapshot-tenant','snap-app','user',1,2)
                        """);
            }
            connection.commit();
        }
    }

    private static String facts(String database) throws SQLException {
        try (var connection = connect(database); var statement = connection.createStatement(); var row = statement.executeQuery("""
                SELECT jsonb_build_object(
                  'task', (SELECT jsonb_agg(to_jsonb(t) ORDER BY task_id) FROM agent_runtime.full_task t),
                  'step', (SELECT jsonb_agg(to_jsonb(s) ORDER BY task_id,step_id) FROM agent_runtime.full_task_step s),
                  'approval', (SELECT jsonb_agg(to_jsonb(a) ORDER BY sequence) FROM agent_runtime.full_write_approval a),
                  'write', (SELECT jsonb_agg(to_jsonb(w) ORDER BY sequence) FROM agent_runtime.full_write_attempt w))
                """)) {
            assertTrue(row.next());
            return row.getString(1);
        }
    }

    private record Database(String database, FullPostgres postgres) {}

    private Database database(String prefix) throws SQLException {
        String database = prefix + UUID.randomUUID().toString().replace("-", "");
        execute("postgres", "CREATE DATABASE " + database);
        var config = JSON.createObjectNode().put("host", "127.0.0.1").put("port", 55498).put("user", "postgres")
                .put("database", database).put("secretRef", "file:postgres.secret").put("sslMode", "disable");
        String ca = System.getenv("AGENT_FULL_SNAPSHOT_TEST_CA");
        if (ca != null) config.put("host", "localhost").put("sslMode", "verify-full").put("sslRootCert", ca);
        return new Database(database, FullPostgres.read(config, work));
    }

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:55498/" + database, "postgres",
                System.getenv("AGENT_FULL_SNAPSHOT_TEST_PASSWORD"));
    }

    private static void execute(String database, String command) throws SQLException {
        try (var connection = connect(database); var statement = connection.createStatement()) {
            statement.execute(command);
        }
    }

    private static boolean hasRestoredSchema(String database) throws SQLException {
        return count(database, "SELECT count(*) FROM pg_catalog.pg_namespace WHERE nspname='agent_runtime'") != 0;
    }

    private static long count(String database, String query) throws SQLException {
        try (var connection = connect(database); var statement = connection.createStatement(); var row = statement.executeQuery(query)) {
            assertTrue(row.next());
            return row.getLong(1);
        }
    }

    private RuntimeInstaller.Installation installation(FullPostgresSnapshot.Handoff handoff) throws Exception {
        return installer.verifyFullHandoff(handoff.bundle(), handoff.deliveryRoot(), handoff.releaseId(), handoff.archiveSha256());
    }

    private RuntimeInstaller installer(String tenant) throws java.io.IOException {
        return new RuntimeInstaller(new InstallConfiguration(tenant, work.resolve("runtime-" + tenant), rootFile,
                work.resolve("trust-" + tenant), "full"), CLOCK);
    }

    private ReleaseTrust publishTrust(RuntimeInstaller affected, int version, String status) throws Exception {
        String expiry = NOW.plusSeconds(3600).toString();
        var key = new TreeMap<>(Map.of("keyId", "snapshot-signer", "algorithm", "Ed25519", "notBefore", NOW.toString(),
                "notAfter", expiry, "publicKey", Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded()),
                "fingerprint", ReleaseTrust.fingerprint(publisher.getPublic()), "status", status));
        var list = new TreeMap<>(Map.of("version", version, "notBefore", NOW.toString(), "expiresAt", expiry, "keys", List.of(key)));
        byte[] bytes = JSON.writeValueAsBytes(list);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(root.getPrivate());
        signer.update(bytes);
        byte[] signed = signer.sign();
        affected.updateTrust(Files.write(Files.createTempFile(work, "trust-", ".json"), bytes),
                Files.write(Files.createTempFile(work, "trust-", ".sig"), signed));
        return ReleaseTrust.read(bytes, signed, root.getPublic());
    }

    private FullPostgresSnapshot.Handoff bundle(int version) throws Exception {
        var delivery = Files.createDirectory(work.resolve("release-" + version));
        var content = Files.createDirectory(delivery.resolve("content"));
        var template = JSON.createObjectNode().put("schemaVersion", 1).put("appCode", "snap-app").put("appName", "Snapshot")
                .put("createdAt", NOW.toString()).put("createdBy", "snapshot-fixture");
        template.putObject("source").put("versionNo", version).put("publishRequestNo", "release-" + version)
                .put("candidateSha256", "a".repeat(64)).put("semanticDigest", "b".repeat(64));
        template.putObject("runtime").put("profile", "full").put("minVersion", "1.0.0").put("maxVersion", "1.x")
                .putArray("requiredCapabilities").add("chat");
        var policy = template.putObject("runtimePolicy").put("planMode", "confirm");
        policy.putObject("session").put("ttlHours", 24).put("maxConcurrent", 20);
        var diagnostics = template.putObject("diagnostics").put("retentionDays", 30).put("defaultExport", "redacted");
        diagnostics.putObject("fieldClassification");
        var smoke = template.putObject("smoke");
        smoke.putArray("cases").addObject().put("id", "sanity").put("path", "smoke/local.json");
        template.putArray("secrets");
        template.putArray("artifacts");
        template.putObject("signature").put("algorithm", "Ed25519").put("keyId", "snapshot-signer")
                .put("fingerprint", ReleaseTrust.fingerprint(publisher.getPublic()));
        write(content, "app/definition.json", JSON.createObjectNode().put("appCode", "snap-app").put("type", "CHAT"));
        write(content, "models/requirements.json",
                JSON.readTree("{\"slots\":[{\"slotId\":\"primary\",\"requiredCapabilities\":[\"chat\"]}]}"));
        write(content, "policies/runtime-policy.json", policy);
        write(content, "diagnostics/config.json", diagnostics);
        write(content, "smoke/manifest.json", smoke);
        write(content, "smoke/local.json", JSON.createObjectNode().put("mock", true));
        write(content, "evals/baseline/dataset.json", JSON.valueToTree(Map.of("datasetSha256", "c".repeat(64),
                "cases", List.of(Map.of("id", "case")))));
        write(content, "evals/reports/platform.json", JSON.valueToTree(Map.of("status", "ACCEPTED", "appCode", "snap-app",
                "reportId", "report-fixture", "candidateSha256", "a".repeat(64), "semanticDigest", "b".repeat(64),
                "datasetSha256", "c".repeat(64))));
        write(content, "sbom/dependencies.json", JSON.createObjectNode());
        byte[] manifest = JSON.writeValueAsBytes(template);
        write(content, "evals/reports/export.json", JSON.valueToTree(Map.of("status", "PASSED", "profile", "full",
                "contentDigest", BundleWriter.contentDigest(content, manifest))));
        Path archive = delivery.resolve("bundle.tar.zst");
        var result = BundleWriter.write(content, archive, manifest, releaseTrust, publisher.getPrivate(), NOW, "1.0.0");
        return new FullPostgresSnapshot.Handoff(archive, delivery, result.releaseId(), result.archiveSha256());
    }

    private static void write(Path content, String name, JsonNode node) throws Exception {
        var file = content.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, JSON.writeValueAsString(node), UTF_8);
    }

    private static void rejected(String code, org.junit.jupiter.api.function.Executable run) {
        assertEquals(code, assertThrows(InstallRejected.class, run).code());
    }
}
