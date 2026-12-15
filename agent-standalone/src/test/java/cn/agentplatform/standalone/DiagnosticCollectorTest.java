package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleVerifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiagnosticCollectorTest {
    private static final Instant NOW = Instant.parse("2026-12-15T04:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String RELEASE = "sha256:" + "1".repeat(64);
    private static final String CONTENT = "sha256:" + "2".repeat(64);
    private static final String HISTORICAL_RELEASE = "sha256:" + "3".repeat(64);
    private static final String HISTORICAL_CONTENT = "sha256:" + "4".repeat(64);
    private static final String ACTOR = "test-owner-identifier";
    private static final String PRIVATE = "alice@example.invalid";
    private static final String CREDENTIAL = "synthetic-sensitive-value";
    @TempDir Path work;

    @Test
    void collectsPrivateEvidenceOutsideSessionStreamAndExportsOneRunInThreeProfiles() throws Exception {
        var fixture = fixture();
        var sessions = fixture.sessions();
        String session = sessions.create(ACTOR);
        String input = "{\"operator\":\"" + PRIVATE + "\",\"body\":\"request-marker\",\"password\":\"" + CREDENTIAL + "\"}";
        var first = sessions.submit(session, ACTOR, "one", input, "private-model", CONTENT);
        var secondSession = sessions.create("other-owner");
        var second = sessions.submit(secondSession, "other-owner", "two", "other-run-marker", "private-model", CONTENT);
        sessions.finish(secondSession, "other-owner", second, "other-run-output", null);
        var writes = WriteLedger.initialize(work, "test-tenant", "proof-app", CLOCK);
        var action = new WriteLedger.Action("tools.approve", "v1", RELEASE, session, first.runId(),
                "sample_call", ACTOR, CONTENT, false, null, null);
        var proposed = writes.request(action);
        writes.decide(proposed.id(), CONTENT, "private-reviewer", true);
        writes.claim(proposed.id(), action);
        assertEquals(1, writes.recoverInterrupted());
        var frozen = DiagnosticPolicy.JSON.createObjectNode();
        var config = work.resolve("runtime.yaml");
        Files.writeString(config, "diagnostics: {retentionDays: 30}\n");
        try (var collector = DiagnosticCollector.open(config, fixture.config(), fixture.state(), CLOCK, frozen)) {
            var arguments = DiagnosticPolicy.JSON.createObjectNode().put("name", "synthetic-argument")
                    .put("header", "Authorization: Bearer embedded-token");
            var reply = DiagnosticPolicy.JSON.createObjectNode().put("business", "tool-business-marker")
                    .put("other", CREDENTIAL);
            collector.toolEvidence(first.runId(), "tools.approve", arguments, reply);
            sessions.finish(session, ACTOR, first, "", "WRITE_OUTCOME_UNKNOWN");
            collector.completed(first.runId());
        }
        var store = new DiagnosticStore(work, fixture.state().installation(),
                new DiagnosticPolicy.Limits(true, 30, 1024 * 1024, 8 * 1024 * 1024), CLOCK);
        assertEquals(List.of(first.runId()), store.list(null, null, 10).stream().map(DiagnosticStore.Preview::runId).toList());
        var run = store.load(first.runId());
        assertTrue(run.privateTools().size() == 1 && run.writes().size() == 1);

        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signer = new RedactedDiagnostics.Signer("test-signing", key.getPrivate());
        var selections = List.of(
                new DiagnosticPolicy.Selection("redacted", null, Set.of(), false),
                new DiagnosticPolicy.Selection("full", "deployment-full", Set.of("run.input", "tool.arguments", "tool.result"), true),
                new DiagnosticPolicy.Selection("custom", "support-tool", Set.of("tool.result"), true));
        for (var selection : selections) {
            var output = work.resolve(selection.profile() + ".zip");
            var actual = new RedactedDiagnostics(CLOCK).export(run, RedactedDiagnostics.reportId(), selection,
                    new DiagnosticScrubber(List.of(CREDENTIAL)), signer, output);
            assertEquals(DiagnosticPolicy.digest(Files.readAllBytes(output)), actual.fileSha256());
            try (var archive = new ZipFile(output.toFile())) {
                var contents = new HashMap<String, byte[]>();
                for (var entry : java.util.Collections.list(archive.entries())) {
                    try (var read = archive.getInputStream(entry)) {
                        contents.put(entry.getName(), read.readAllBytes());
                    }
                }
                var signature = Signature.getInstance("Ed25519");
                signature.initVerify(key.getPublic());
                signature.update(contents.get("manifest.json"));
                assertTrue(signature.verify(contents.get("manifest.sig")));
                var manifest = DiagnosticPolicy.JSON.readTree(contents.get("manifest.json"));
                var report = DiagnosticPolicy.JSON.readTree(contents.get("report.json"));
                assertEquals("WRITE_OUTCOME_UNKNOWN", report.at("/error/code").asText());
                assertEquals("UNKNOWN", report.at("/confirmations/0/state").asText());
                assertEquals(first.runId(), report.at("/run/runId").asText());
                assertEquals(selection.profile(), manifest.path("profile").asText());
                assertEquals(contents.size() - 2, manifest.path("files").size());
                for (var listed : manifest.path("files")) {
                    var data = contents.get(listed.path("path").asText());
                    assertEquals(data.length, listed.path("size").asInt());
                    assertEquals(DiagnosticPolicy.digest(data), listed.path("sha256").asText());
                }
                var all = contents.values().stream()
                        .map(bytes -> new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).toList();
                for (String marker : List.of(CREDENTIAL, "embedded-token", "other-run-marker", "other-run-output",
                        ACTOR, "private-reviewer")) {
                    assertFalse(all.stream().anyMatch(file -> file.contains(marker)));
                }
                boolean full = "full".equals(selection.profile());
                boolean redacted = "redacted".equals(selection.profile());
                assertEquals(full, all.stream().anyMatch(file -> file.contains(PRIVATE)));
                assertEquals(full, all.stream().anyMatch(file -> file.contains("request-marker")));
                assertEquals(!redacted, all.stream().anyMatch(file -> file.contains("tool-business-marker")));
                assertEquals(full, contents.containsKey("trace/steps.json"));
            }
        }
        var source = sessions.events(session, ACTOR, 0, 10);
        assertTrue(source.stream().anyMatch(event -> input.equals(event.data().path("text").asText())));
        assertFalse(source.stream().anyMatch(event -> event.data().toString().contains("synthetic-argument")));
    }

    @Test
    void capacityPausesCaptureAndOnlyExplicitPurgeCanClearItsRetainedRows() throws Exception {
        var fixture = fixture();
        var store = new DiagnosticStore(work, fixture.state().installation(),
                new DiagnosticPolicy.Limits(true, 30, 2048, 3000), CLOCK);
        store.initialize(true);
        var first = run("a", "x".repeat(1300));
        var second = run("b", "y".repeat(1300));
        assertEquals(DiagnosticStore.Capture.SAVED, store.retain(first));
        assertEquals(DiagnosticStore.Capture.CAPACITY_REACHED, store.retain(second));
        assertTrue(store.paused());
        assertEquals(DiagnosticStore.Capture.PAUSED, store.retain(run("c", "tiny")));
        assertEquals(first.id(), store.load(first.id()).id());
        var result = store.purge(NOW.plusSeconds(1));
        assertEquals(1, result.deleted());
        assertFalse(result.paused());
        assertThrows(InstallRejected.class, () -> store.load(first.id()));
        assertEquals(DiagnosticStore.Capture.EXPIRED, store.retain(first));

    }

    @Test
    void signedRetentionHidesEvidenceUntilAnExplicitPurgeRemovesIt() throws Exception {
        var fixture = fixture();
        var limit = new DiagnosticPolicy.Limits(true, 1, 2048, 3000);
        var current = new DiagnosticStore(work, fixture.state().installation(), limit, CLOCK);
        current.initialize(true);
        var run = run("a", "one readable item");
        assertEquals(DiagnosticStore.Capture.SAVED, current.retain(run));
        var later = new DiagnosticStore(work, fixture.state().installation(),
                new DiagnosticPolicy.Limits(true, 30, 2048, 3000), Clock.offset(CLOCK, Duration.ofDays(2)));
        assertEquals(1, current.list(null, null, 10).size());
        assertEquals(0, later.list(null, null, 10).size());
        assertThrows(InstallRejected.class, () -> later.load(run.id()));
        assertEquals(1, later.purge(NOW.plusSeconds(1)).deleted());
    }

    @Test
    void anOperatorCannotUseAnotherConfigurationOrAnUnappliedEditToGrantDiagnosticFields() throws Exception {
        var fixture = fixture();
        var policy = new DiagnosticPolicy.Limits(true, 30, 2048, 3000);
        var deploymentFile = Files.writeString(work.resolve("deployed.yaml"), "diagnostics: {}\n");
        var forgedFile = Files.writeString(work.resolve("operator.yaml"), "diagnostics: {}\n");
        var permitted = DiagnosticPolicy.JSON.valueToTree(Map.of("diagnostics", Map.of("fullFields", List.of("run.input"))));
        var widened = DiagnosticPolicy.JSON.valueToTree(
                Map.of("diagnostics", Map.of("fullFields", List.of("run.input", "tool.arguments"))));
        var trusted = DiagnosticPolicy.deployment(deploymentFile, permitted);
        var forged = DiagnosticPolicy.deployment(forgedFile, widened);
        var edited = DiagnosticPolicy.deployment(deploymentFile, widened);
        var store = new DiagnosticStore(work, fixture.state().installation(), policy, CLOCK);
        assertFalse(store.checkDeployment(trusted));
        store.initialize(true, trusted);
        assertTrue(store.checkDeployment(trusted));
        assertEquals("DIAGNOSTIC_DEPLOYMENT_POLICY_MISMATCH",
                assertThrows(InstallRejected.class, () -> store.checkDeployment(forged)).code());
        assertEquals("DIAGNOSTIC_DEPLOYMENT_POLICY_MISMATCH",
                assertThrows(InstallRejected.class, () -> store.initialize(true, forged)).code());
        assertEquals("DIAGNOSTIC_DEPLOYMENT_POLICY_MISMATCH",
                assertThrows(InstallRejected.class, () -> store.checkDeployment(edited)).code());
        store.initialize(true, edited);
        assertTrue(store.checkDeployment(edited));
    }

    @Test
    void migratedRunsKeepTheirHistoricalIdentityAndCannotBorrowNewReleaseBodyPermission() throws Exception {
        var fixture = fixture();
        String session = fixture.sessions().create(ACTOR);
        var run = fixture.sessions().submit(session, ACTOR, "one", "old-body", "old-model", CONTENT);
        fixture.sessions().finish(session, ACTOR, run, "old-output", null);
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.state().database());
             var update = db.prepareStatement("UPDATE runtime_turn SET release_id=?, release_content_digest=?")) {
            update.setString(1, HISTORICAL_RELEASE);
            update.setString(2, HISTORICAL_CONTENT);
            update.executeUpdate();
        }
        var old = DiagnosticEvidence.read(fixture.state(), work, run.runId(), 2048,
                DiagnosticPolicy.JSON.createObjectNode(), List.of());
        assertEquals(HISTORICAL_RELEASE, old.releaseId());
        assertEquals(HISTORICAL_CONTENT, old.contentDigest());
        assertTrue(DiagnosticPolicy.markedCredential(old.frozen(), "run.input"));
        var policy = DiagnosticPolicy.parse(DiagnosticPolicy.JSON.valueToTree(
                Map.of("diagnostics", Map.of("fullFields", List.of("run.input", "run.output")))), work);
        assertTrue(policy.select("full", null, null, old.frozen()).fields().isEmpty());
        var output = work.resolve("old.zip");
        var archive = new RedactedDiagnostics(CLOCK);
        var selection = policy.select("full", null, null, old.frozen());
        var receipt = archive.export(old, RedactedDiagnostics.reportId(), selection, new DiagnosticScrubber(List.of()), null, output);
        assertEquals(DiagnosticPolicy.digest(Files.readAllBytes(output)), receipt.fileSha256());
        try (var zip = new ZipFile(output.toFile()); var report = zip.getInputStream(zip.getEntry("report.json"))) {
            assertEquals(HISTORICAL_RELEASE, DiagnosticPolicy.JSON.readTree(report).at("/app/releaseId").asText());
            assertFalse(java.util.Collections.list(zip.entries()).stream().anyMatch(entry -> entry.getName().equals("logs/bodies.json")));
        }
    }

    private Fixture fixture() throws Exception {
        var app = new BundleVerifier.AppInfo("proof-app", "department", 1, "CHAT", "test", 24, 5);
        var config = new InstallConfiguration("test-tenant", work, work.resolve("public"), work.resolve("trust"), "lite");
        var install = new RuntimeInstaller.Installation("test-tenant", "proof-app", RELEASE, CONTENT, RELEASE, "lite", 1, true);
        var database = work.resolve("state.sqlite");
        return new Fixture(config, new RuntimeInstaller.MaintenanceState(install, database),
                new SessionState(database, config.tenant(), app, install.releaseId(), CLOCK));
    }

    private static DiagnosticEvidence.Run run(String marker, String body) {
        long timestamp = NOW.toEpochMilli();
        var data = DiagnosticPolicy.JSON.createObjectNode().put("text", body);
        return new DiagnosticEvidence.Run("r_" + marker.repeat(32), "proof-app", RELEASE, CONTENT, "lite",
                "FAILED", "TURN_FAILED", CONTENT, timestamp, 1,
                List.of(new DiagnosticEvidence.Event(1, "user/message", timestamp, data)),
                List.of(), List.of(), DiagnosticPolicy.JSON.createObjectNode());
    }

    private record Fixture(InstallConfiguration config, RuntimeInstaller.MaintenanceState state, SessionState sessions) {}
}
