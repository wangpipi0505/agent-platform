package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleRejectedException;
import cn.agentplatform.bundle.BundleVerifier;
import cn.agentplatform.bundle.BundleWriter;
import cn.agentplatform.bundle.ReleaseTrust;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeInstallerTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path work;
    private KeyPair trustRoot;
    private KeyPair publishing;
    private ReleaseTrust trust;
    private RuntimeInstaller installer;
    private Path runtime;

    record Delivery(Path archive, BundleVerifier.Result verified) {}

    @BeforeEach
    void initializeSigners() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        trustRoot = generator.generateKeyPair();
        publishing = generator.generateKeyPair();
        var rootPub = Files.writeString(work.resolve("root.pub"),
                Base64.getEncoder().encodeToString(trustRoot.getPublic().getEncoded()));
        runtime = work.resolve("runtime");
        installer = new RuntimeInstaller(new InstallConfiguration("test-tenant", runtime,
                rootPub, work.resolve("trust"), "lite"), Clock.fixed(NOW, ZoneOffset.UTC));
        trust = publishTrust(1, "ACTIVE");
    }

    private ReleaseTrust publishTrust(int version, String keyStatus) throws Exception {
        return publishTrust(version, List.of(trustKey("release", publishing, keyStatus)));
    }

    private Map<String, Object> trustKey(String id, KeyPair key, String status) {
        String ends = NOW.plusSeconds(3600).toString();
        return new TreeMap<>(Map.of("keyId", id, "algorithm", "Ed25519",
                "publicKey", Base64.getEncoder().encodeToString(key.getPublic().getEncoded()),
                "fingerprint", ReleaseTrust.fingerprint(key.getPublic()), "status", status,
                "notBefore", NOW.toString(), "notAfter", ends));
    }

    private ReleaseTrust publishTrust(int version, List<Map<String, Object>> keys) throws Exception {
        String ends = NOW.plusSeconds(3600).toString();
        var list = JSON.createObjectNode().put("expiresAt", ends).put("notBefore", NOW.toString()).put("version", version);
        // These fields and the key use lexicographic JSON ordering for the root signature.
        list.set("keys", JSON.valueToTree(keys));
        byte[] canonical = JSON.writeValueAsBytes(new TreeMap<String, Object>(JSON.convertValue(list, Map.class)));
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(trustRoot.getPrivate());
        signature.update(canonical);
        byte[] trustSignature = signature.sign();
        installer.updateTrust(Files.write(work.resolve("trust-" + version + ".json"), canonical),
                Files.write(work.resolve("trust-" + version + ".sig"), trustSignature));
        return ReleaseTrust.read(canonical, trustSignature, trustRoot.getPublic());
    }

    @Test
    void rejectsAnotherApplicationAndRetainsTheOriginalActiveState() throws Exception {
        var first = delivery("primary");
        var second = delivery("different");
        var original = install(first);
        assertEquals("primary", original.appCode());
        var failure = assertThrows(InstallRejected.class, () -> install(second));
        assertEquals("SECOND_APPLICATION_DENIED", failure.code());
        assertEquals(original, installer.installed());
        assertEquals(original, install(first));

        try (var paths = Files.list(runtime.resolve("releases"))) {
            assertEquals(1, paths.count());
        }
    }

    @Test
    void resumesVerifiedStagingWhenAnInterruptionPrecedesPointerActivation() throws Exception {
        var delivery = delivery("resume");
        var installed = install(delivery);
        Files.delete(runtime.resolve("active.json"));
        var notInstalled = assertThrows(InstallRejected.class, installer::installed);
        assertEquals("RUNTIME_NOT_INSTALLED", notInstalled.code());
        assertEquals(installed, install(delivery));
        assertEquals(installed, installer.installed());
    }

    @Test
    void mismatchedHandoffLeavesNoActiveInstallation() throws Exception {
        var proof = delivery("proof");
        var failure = assertThrows(InstallRejected.class, () -> installer.install(proof.archive(),
                proof.archive().getParent(), "lite", "sha256:" + "0".repeat(64), proof.verified().archiveSha256()));
        assertEquals("BUNDLE_RELEASE_ID_MISMATCH", failure.code());
        assertFalse(Files.exists(runtime.resolve("active.json")));
    }

    @Test
    void verifiesTheSameSignedArchiveForFullWithoutActivatingLite() throws Exception {
        var proof = delivery("proof-full");
        var install = fullInstaller().verifyFullHandoff(proof.archive(), proof.archive().getParent(),
                proof.verified().releaseId(), proof.verified().archiveSha256());
        assertEquals("full", install.profile());
        assertEquals(proof.verified().releaseId(), install.releaseId());
        assertEquals(proof.verified().archiveSha256(), install.archiveSha256());
        assertEquals(proof.verified().contentDigest(), install.contentDigest());
        assertFalse(Files.exists(work.resolve("full-runtime")));
    }

    @Test
    void refusesUnboundFullHandoffsAndRechecksCurrentTrust() throws Exception {
        var proof = delivery("proof-full");
        Path archive = proof.archive();
        Path sidecars = archive.getParent();
        var full = fullInstaller();
        assertEquals("BUNDLE_HANDOFF_REQUIRED", assertThrows(InstallRejected.class, () ->
                full.verifyFullHandoff(archive, sidecars, proof.verified().releaseId(), null)).code());
        assertEquals("BUNDLE_ARCHIVE_DIGEST_MISMATCH", assertThrows(BundleRejectedException.class, () ->
                full.verifyFullHandoff(archive, sidecars, proof.verified().releaseId(), "sha256:" + "0".repeat(64))).code());
        assertEquals("BUNDLE_RELEASE_ID_MISMATCH", assertThrows(InstallRejected.class, () ->
                full.verifyFullHandoff(archive, sidecars, "sha256:" + "0".repeat(64),
                        proof.verified().archiveSha256())).code());
        publishTrust(2, "REVOKED");
        assertThrows(BundleRejectedException.class, () ->
                full.verifyFullHandoff(archive, sidecars, proof.verified().releaseId(), proof.verified().archiveSha256()));
        assertFalse(Files.exists(work.resolve("full-runtime")));
    }

    private RuntimeInstaller fullInstaller() throws Exception {
        return new RuntimeInstaller(new InstallConfiguration("test-tenant", work.resolve("full-runtime"),
                work.resolve("root.pub"), work.resolve("trust"), "full"), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void restoresOnlyVerifiedSnapshotAndPreservesWriteHistory() throws Exception {
        var installed = install(delivery("proof"));
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var database = installer.maintenanceState().database();
        var app = new BundleVerifier.AppInfo("proof", "Proof", 1, "CHAT", "Test", 24, 3);
        var before = new SessionState(database, installed.tenant(), app, installed.releaseId(), clock);
        var seed = before.create("snapshot-owner");
        var snapshot = work.resolve("snapshot.sqlite");
        String digest = SqliteBackup.copy(database, snapshot).sha256();
        var newer = before.create("later-owner");
        var ledger = WriteLedger.initialize(runtime, installed.tenant(), installed.appCode(), clock);
        var action = new WriteLedger.Action("synthetic-write", "v1", installed.releaseId(), newer, "run-1", "call-1",
                "later-owner", digest, true, "intent-1", NOW.plus(Duration.ofHours(1)));
        var approval = ledger.request(action);
        ledger.decide(approval.id(), digest, "operator", true);
        ledger.claim(approval.id(), action);
        ledger.recoverInterrupted();

        var unresolved = assertThrows(InstallRejected.class, () -> installer.restore(snapshot, digest));
        assertEquals("RESTORE_WRITES_UNRESOLVED", unresolved.code());
        assertEquals(database, installer.maintenanceState().database());
        ledger.reconcile(approval.id(), "operator", true, digest);

        var badDigest = assertThrows(InstallRejected.class,
                () -> installer.restore(snapshot, "sha256:" + "0".repeat(64)));
        assertEquals("BACKUP_DIGEST_MISMATCH", badDigest.code());
        assertEquals(database, installer.maintenanceState().database());
        try (var running = FileChannel.open(runtime.resolve("runtime.lock"),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             var held = running.lock()) {
            var active = assertThrows(InstallRejected.class, () -> installer.restore(snapshot, digest));
            assertEquals("RESTORE_RUNTIME_ACTIVE", active.code());
        }

        assertEquals(installed, installer.restore(snapshot, digest));
        var restored = installer.maintenanceState().database();
        assertNotEquals(database, restored);
        var after = new SessionState(restored, installed.tenant(), app, installed.releaseId(), clock);
        assertEquals(seed, after.get(seed, "snapshot-owner").sessionId());
        assertEquals(404, assertThrows(RequestRejected.class, () -> after.get(newer, "later-owner")).status());
        assertEquals(newer, before.get(newer, "later-owner").sessionId());
        assertEquals(WriteLedger.State.APPLIED, ledger.request(action).state());
        assertEquals(installed, installer.installed());
    }

    @Test
    void refusesRestoreUnderCurrentTrustWhenTheSnapshotReleaseWasRevoked() throws Exception {
        var installed = install(delivery("proof"));
        var database = installer.maintenanceState().database();
        var snapshot = work.resolve("before-revocation.sqlite");
        String digest = SqliteBackup.copy(database, snapshot).sha256();
        WriteLedger.initialize(runtime, installed.tenant(), installed.appCode(), Clock.fixed(NOW, ZoneOffset.UTC));
        publishTrust(2, "REVOKED");

        var revoked = assertThrows(BundleRejectedException.class, () -> installer.restore(snapshot, digest));
        assertEquals("RELEASE_KEY_REVOKED", revoked.code());
        assertEquals(database, installer.maintenanceState().database());
        var rollback = assertThrows(BundleRejectedException.class, () ->
                installer.updateTrust(work.resolve("trust-1.json"), work.resolve("trust-1.sig")));
        assertEquals("TRUST_ROLLBACK", rollback.code());
    }

    @Test
    void drainsAcceptedWorkBeforeSwitchAndMaintainsReadOnlyAcrossTheTimeout() throws Exception {
        var prior = install(delivery("proof"));
        var next = delivery("proof", 2);
        ledger(prior);
        var oldSessions = sessions(prior);
        String session = oldSessions.create("first-user");
        var turn = oldSessions.submit(session, "first-user", "pending-before-upgrade", "fixture", "model", prior.contentDigest());
        var calls = new AtomicInteger();
        RuntimeInstaller.Smoke smoke = candidate -> calls.incrementAndGet();

        try (var running = installer.openRuntimeLock(); var held = running.lock()) {
            var timeout = upgrade(next, Duration.ZERO, smoke);
            assertEquals("READ_ONLY_TIMEOUT", timeout.status());
            assertEquals(1, timeout.activeRuns());
            assertEquals(prior, installer.installed());
            var admission = assertThrows(RequestRejected.class, () -> new RuntimeMaintenance(runtime).admit());
            assertEquals("RUNTIME_MAINTENANCE_READ_ONLY", admission.code());
            assertEquals(session, oldSessions.get(session, "first-user").sessionId());
            oldSessions.finish(session, "first-user", turn, "finished during drain", null);

            var ready = upgrade(next, Duration.ZERO, smoke);
            assertEquals("READY_TO_STOP", ready.status());
            assertEquals(RuntimeMaintenance.Mode.READ_ONLY, installer.maintenance().status().mode());
            assertEquals(0, calls.get());
        }

        var changed = upgrade(next, Duration.ZERO, smoke);
        assertEquals("UPGRADED", changed.status());
        assertEquals(next.verified().releaseId(), installer.installed().releaseId());
        assertEquals(1, calls.get());
        try (var admission = installer.maintenance().admit()) {
            assertNotNull(admission);
            assertEquals(RuntimeMaintenance.Mode.ACCEPTING, installer.maintenance().status().mode());
        }
        assertEquals(session, sessions(installer.installed()).get(session, "first-user").sessionId());
        var latest = installer.maintenanceState().database();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + latest.toUri().toASCIIString() + "?mode=ro");
             var query = db.createStatement();
             var row = query.executeQuery("SELECT release_id,release_content_digest FROM runtime_turn")) {
            assertTrue(row.next());
            assertEquals(prior.releaseId(), row.getString(1));
            assertEquals(prior.contentDigest(), row.getString(2));
        }
    }

    @Test
    void interruptedWriteMustBeReconciledBeforeUpgradeOrResumingAdmissions() throws Exception {
        var prior = install(delivery("proof"));
        var next = delivery("proof", 2);
        var original = installer.maintenanceState().database();
        var ledger = ledger(prior);
        var attempt = ledger.request(action(prior, "first-intent"));
        ledger.decide(attempt.id(), prior.contentDigest(), "reviewer", true);
        ledger.claim(attempt.id(), action(prior, "first-intent"));

        var unresolved = upgrade(next, Duration.ZERO, candidate -> {});
        assertEquals("READ_ONLY_RECONCILIATION", unresolved.status());
        assertEquals(1, unresolved.outcomeUnknown());
        assertEquals(original, installer.maintenanceState().database());
        assertEquals(WriteLedger.State.UNKNOWN, ledger.request(action(prior, "first-intent")).state());
        assertEquals("MAINTENANCE_WRITES_UNRESOLVED",
                assertThrows(InstallRejected.class, installer::resumeMaintenance).code());
        assertThrows(RequestRejected.class, () -> installer.maintenance().admit());

        ledger.reconcile(attempt.id(), "reviewer", true, prior.contentDigest());
        assertEquals("UPGRADED", upgrade(next, Duration.ZERO, candidate -> {}).status());
        assertEquals(WriteLedger.State.APPLIED, ledger.request(action(prior, "first-intent")).state());
    }

    @Test
    void keepsThePreviousSnapshotAvailableWhenMigrationOrSmokeFails() throws Exception {
        var prior = install(delivery("proof"));
        var next = delivery("proof", 2);
        var old = installer.maintenanceState().database();
        var original = sessions(prior);
        var session = original.create("first-user");
        setUserVersion(old, 99);
        var migration = assertThrows(InstallRejected.class, () -> upgrade(next, Duration.ZERO, candidate -> {
            throw new AssertionError("A failed migration must not reach smoke");
        }));
        assertEquals("UPGRADE_SCHEMA_UNSUPPORTED", migration.code());
        assertEquals(old, installer.maintenanceState().database());
        assertEquals(RuntimeMaintenance.Mode.ACCEPTING, installer.maintenance().status().mode());
        assertEquals(session, original.get(session, "first-user").sessionId());

        setUserVersion(old, 1);
        var smoke = assertThrows(InstallRejected.class, () -> upgrade(next, Duration.ZERO, candidate -> {
            assertNotEquals(old, candidate.database());
            assertEquals(next.verified().releaseId(), candidate.installation().releaseId());
            throw new InstallRejected("MODEL_CONNECTION_UNAVAILABLE", "Local test probe failed");
        }));
        assertEquals("MODEL_CONNECTION_UNAVAILABLE", smoke.code());
        assertEquals(prior, installer.installed());
        assertEquals(old, installer.maintenanceState().database());
        assertEquals(RuntimeMaintenance.Mode.ACCEPTING, installer.maintenance().status().mode());
        assertEquals("UPGRADED", upgrade(next, Duration.ZERO, candidate -> {}).status());
    }

    @Test
    void rollbackRestoresPairedSnapshotWithoutRewindingTrustOrWriteHistory() throws Exception {
        var prior = install(delivery("proof"));
        var next = delivery("proof", 2);
        var original = sessions(prior);
        var oldSession = original.create("first-user");
        assertEquals("UPGRADED", upgrade(next, Duration.ZERO, candidate -> {}).status());
        var upgraded = installer.installed();
        var newSession = sessions(upgraded).create("first-user");
        var writes = ledger(upgraded);
        var tool = action(upgraded, "new-intent");
        var approval = writes.request(tool);
        writes.decide(approval.id(), upgraded.contentDigest(), "reviewer", true);
        writes.applied(writes.claim(approval.id(), tool), upgraded.contentDigest());
        publishTrust(2, "ACTIVE");

        var failed = assertThrows(InstallRejected.class, () -> installer.rollback(Duration.ZERO, candidate -> {
            throw new InstallRejected("MODEL_CONNECTION_UNAVAILABLE", "Local rollback smoke failed");
        }));
        assertEquals("MODEL_CONNECTION_UNAVAILABLE", failed.code());
        assertEquals(upgraded.releaseId(), installer.installed().releaseId());
        assertEquals(newSession, sessions(installer.installed()).get(newSession, "first-user").sessionId());

        var rollback = installer.rollback(Duration.ZERO, candidate -> {});
        assertEquals("ROLLED_BACK", rollback.status());
        assertEquals(prior.releaseId(), rollback.installation().releaseId());
        assertEquals(2, rollback.installation().trustVersion());
        var restored = sessions(rollback.installation());
        assertEquals(oldSession, restored.get(oldSession, "first-user").sessionId());
        assertEquals(404, assertThrows(RequestRejected.class, () -> restored.get(newSession, "first-user")).status());
        assertEquals(WriteLedger.State.APPLIED, writes.request(tool).state());
        assertEquals(RuntimeMaintenance.Mode.ACCEPTING, installer.maintenance().status().mode());
    }

    @Test
    void deniesRollbackWhenOnlyTheOldSigningKeyWasRevoked() throws Exception {
        var prior = install(delivery("proof"));
        var replacement = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        trust = publishTrust(2, List.of(trustKey("release", publishing, "ACTIVE"),
                trustKey("next-release", replacement, "ACTIVE")));
        var next = delivery("proof", 2, "next-release", replacement);
        assertEquals("UPGRADED", upgrade(next, Duration.ZERO, candidate -> {}).status());
        publishTrust(3, List.of(trustKey("release", publishing, "REVOKED"),
                trustKey("next-release", replacement, "ACTIVE")));

        var revoked = assertThrows(BundleRejectedException.class, () -> installer.rollback(Duration.ZERO, candidate -> {
            throw new AssertionError("A revoked release must not reach smoke");
        }));
        assertEquals("RELEASE_KEY_REVOKED", revoked.code());
        assertEquals(next.verified().releaseId(), installer.installed().releaseId());
        assertNotEquals(prior.releaseId(), installer.installed().releaseId());
        assertEquals(3, installer.installed().trustVersion());
        assertEquals(RuntimeMaintenance.Mode.ACCEPTING, installer.maintenance().status().mode());
    }

    @Test
    void rechecksTheRollbackReleaseOnActivationAfterTrustChangesDuringSmoke() throws Exception {
        var prior = install(delivery("proof"));
        var replacement = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        trust = publishTrust(2, List.of(trustKey("release", publishing, "ACTIVE"),
                trustKey("next-release", replacement, "ACTIVE")));
        var next = delivery("proof", 2, "next-release", replacement);
        var db = installer.maintenanceState().database();

        var revoked = assertThrows(BundleRejectedException.class, () -> upgrade(next, Duration.ZERO, candidate -> {
            try {
                publishTrust(3, List.of(trustKey("release", publishing, "REVOKED"),
                        trustKey("next-release", replacement, "ACTIVE")));
            } catch (Exception testTrustFailure) {
                throw new java.io.IOException("Could not update the test trust", testTrustFailure);
            }
        }));
        assertEquals("RELEASE_KEY_REVOKED", revoked.code());
        assertEquals(prior.releaseId(), installer.maintenanceState().installation().releaseId());
        assertEquals(db, installer.maintenanceState().database());
        assertThrows(RequestRejected.class, () -> installer.maintenance().admit());
    }

    private RuntimeInstaller.Change upgrade(Delivery delivery, Duration duration, RuntimeInstaller.Smoke smoke)
            throws Exception {
        return installer.upgrade(delivery.archive(), delivery.archive().getParent(), delivery.verified().releaseId(),
                delivery.verified().archiveSha256(), duration, smoke);
    }

    private SessionState sessions(RuntimeInstaller.Installation release) throws Exception {
        return new SessionState(installer.maintenanceState().database(), release.tenant(),
                new BundleVerifier.AppInfo(release.appCode(), "Proof", 1, "CHAT", "Test", 24, 3),
                release.releaseId(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private WriteLedger ledger(RuntimeInstaller.Installation release) throws Exception {
        return WriteLedger.initialize(runtime, release.tenant(), release.appCode(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static WriteLedger.Action action(RuntimeInstaller.Installation release, String intent) {
        return new WriteLedger.Action("synthetic-write", "v1", release.releaseId(), "fixture-session", "fixture-run",
                "fixture-call", "first-user", release.contentDigest(), true, intent, NOW.plus(Duration.ofHours(1)));
    }

    private static void setUserVersion(Path database, int version) throws Exception {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=rw");
             var sql = db.createStatement()) {
            sql.executeUpdate("PRAGMA user_version=" + version);
        }
    }

    private RuntimeInstaller.Installation install(Delivery delivery) throws Exception {
        return installer.install(delivery.archive(), delivery.archive().getParent(), "lite",
                delivery.verified().releaseId(), delivery.verified().archiveSha256());
    }

    private Delivery delivery(String app) throws Exception {
        return delivery(app, 1);
    }

    private Delivery delivery(String app, int version) throws Exception {
        return delivery(app, version, "release", publishing);
    }

    private Delivery delivery(String app, int version, String keyId, KeyPair signer) throws Exception {
        var root = Files.createDirectory(work.resolve(app + "-v" + version));
        var content = Files.createDirectory(root.resolve("content"));
        String candidate = "a".repeat(64);
        String semantic = "b".repeat(64);
        String dataset = "c".repeat(64);
        String material = "fixture material";
        var sidecar = Files.writeString(root.resolve("material.txt"), material);
        String sha = "sha256:" + java.util.HexFormat.of().formatHex(java.security.MessageDigest
                .getInstance("SHA-256").digest(Files.readAllBytes(sidecar)));

        var manifest = JSON.createObjectNode().put("schemaVersion", 1).put("appCode", app).put("appName", app)
                .put("createdAt", NOW.toString()).put("createdBy", "fixture");
        manifest.putObject("source").put("versionNo", version).put("publishRequestNo", "fixture-" + version)
                .put("candidateSha256", candidate).put("semanticDigest", semantic);
        manifest.putObject("runtime").put("profile", "lite").put("minVersion", "1.0.0")
                .put("maxVersion", "1.x").putArray("requiredCapabilities").add("chat");
        var policy = manifest.putObject("runtimePolicy").put("planMode", "confirm");
        policy.putObject("session").put("ttlHours", 24).put("maxConcurrent", 20);
        var diagnostics = manifest.putObject("diagnostics").put("retentionDays", 30).put("defaultExport", "redacted");
        diagnostics.putObject("fieldClassification");
        var smoke = manifest.putObject("smoke");
        smoke.putArray("cases").addObject().put("id", "local").put("path", "smoke/local.json");
        manifest.putArray("secrets");
        manifest.putArray("artifacts").addObject().put("artifactId", "material").put("type", "file")
                .put("contentDigest", sha).put("sha256", sha).putObject("location")
                .put("kind", "sidecar").put("path", "material.txt");
        manifest.putObject("signature").put("keyId", keyId).put("algorithm", "Ed25519")
                .put("fingerprint", ReleaseTrust.fingerprint(signer.getPublic()));

        file(content, "app/definition.json", JSON.createObjectNode().put("appCode", app).put("type", "CHAT"));
        file(content, "models/requirements.json",
                JSON.readTree("{\"slots\":[{\"slotId\":\"primary\",\"requiredCapabilities\":[\"chat\"]}]}"));
        file(content, "policies/runtime-policy.json", policy);
        file(content, "diagnostics/config.json", diagnostics);
        file(content, "smoke/manifest.json", smoke);
        file(content, "smoke/local.json", JSON.createObjectNode().put("mock", true));
        file(content, "evals/baseline/dataset.json",
                JSON.valueToTree(Map.of("datasetSha256", dataset, "cases", java.util.List.of(Map.of("id", "local")))));
        file(content, "evals/reports/platform.json", JSON.valueToTree(Map.of("status", "ACCEPTED", "appCode", app,
                "reportId", "report-fixture", "candidateSha256", candidate, "semanticDigest", semantic,
                "datasetSha256", dataset)));
        file(content, "sbom/dependencies.json", JSON.createObjectNode());
        byte[] template = JSON.writeValueAsBytes(manifest);
        var digest = BundleWriter.contentDigest(content, template);
        file(content, "evals/reports/export.json",
                JSON.valueToTree(Map.of("status", "PASSED", "profile", "lite", "contentDigest", digest)));
        var archive = root.resolve("bundle.tar.zst");
        return new Delivery(archive, BundleWriter.write(content, archive, template,
                trust, signer.getPrivate(), NOW, "1.0.0"));
    }

    private static void file(Path root, String name, JsonNode content) throws Exception {
        var path = root.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, JSON.writeValueAsString(content), StandardCharsets.UTF_8);
    }
}
