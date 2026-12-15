package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.agentplatform.bundle.BundleVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RedactedDiagnosticsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RELEASE = "sha256:" + "1".repeat(64);
    private static final String CONTENT = "sha256:" + "2".repeat(64);
    private static final String MODEL_DIGEST = "sha256:" + "3".repeat(64);
    private static final String ACTOR = "private-actor";
    private static final String INPUT = "alice@example.invalid Authorization: Bearer synthetic-private-credential";
    private static final String OUTPUT = "business-output-with-private-data";
    private static final String MODEL_LABEL = "deploy-connection-name";
    @TempDir Path work;

    @Test
    void exportsOnlySelectedEventsAndHashesWithoutReadingMessageBodiesOrOverwriting() throws Exception {
        var database = work.resolve("state.sqlite");
        var sessions = sessions(database, "test-tenant");
        String session = sessions.create(ACTOR);
        var first = sessions.submit(session, ACTOR, "turn1", INPUT, MODEL_LABEL, MODEL_DIGEST);
        sessions.finish(session, ACTOR, first, OUTPUT, null);
        var second = sessions.submit(session, ACTOR, "turn2", "other private input", MODEL_LABEL, MODEL_DIGEST);
        sessions.finish(session, ACTOR, second, "", "MODEL_AUTH_FAILED");
        var exporter = new RedactedDiagnostics(Clock.systemUTC());
        Path output = work.resolve("bundle.zip");

        var receipt = exporter.export(state(database), first.runId(), output);
        byte[] original = Files.readAllBytes(output);
        assertEquals(sha(original), receipt.fileSha256());
        try (var zip = new ZipFile(output.toFile(), UTF_8)) {
            var files = new HashMap<String, byte[]>();
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                try (var input = zip.getInputStream(entry)) {
                    byte[] bytes = input.readAllBytes();
                    files.put(entry.getName(), bytes);
                    String contents = new String(bytes, UTF_8);
                    for (String privateValue : List.of(ACTOR, INPUT, "alice@example.invalid",
                            "synthetic-private-credential", OUTPUT, MODEL_LABEL, second.runId())) {
                        assertFalse(contents.contains(privateValue), entry.getName());
                    }
                }
            }
            assertEquals(Set.of("manifest.json", "report.json", "report.md", "logs/run.jsonl", "config/runtime.json"),
                    files.keySet());
            var manifest = JSON.readTree(files.get("manifest.json"));
            assertEquals(receipt.reportId(), manifest.path("reportId").asText());
            assertEquals("redacted", manifest.path("profile").asText());
            assertEquals(4, manifest.path("files").size());
            for (var file : manifest.path("files")) {
                byte[] contents = files.get(file.path("path").asText());
                assertEquals(contents.length, file.path("size").asInt());
                assertEquals(sha(contents), file.path("sha256").asText());
            }
            var report = JSON.readTree(files.get("report.json"));
            assertEquals(RELEASE, report.path("app").path("releaseId").asText());
            assertEquals(first.runId(), report.path("run").path("runId").asText());
            assertEquals("SUCCEEDED", report.path("run").path("status").asText());
            assertTrue(report.path("run").path("durationMs").isIntegralNumber());
            var events = new String(files.get("logs/run.jsonl"), UTF_8).lines().toList();
            assertEquals(4, events.size());
            for (String event : events) assertEquals(1, JSON.readTree(event).path("turn").asInt());
        }
        var fault = work.resolve("failed.zip");
        exporter.export(state(database), second.runId(), fault);
        try (var zip = new ZipFile(fault.toFile(), UTF_8);
             var input = zip.getInputStream(zip.getEntry("report.json"))) {
            var report = JSON.readTree(input);
            assertEquals("FAILED", report.path("run").path("status").asText());
            assertEquals("MODEL_AUTH_FAILED", report.path("error").path("code").asText());
            assertEquals("AUTH", report.path("error").path("category").asText());
        }
        String rejection = assertThrows(InstallRejected.class,
                () -> exporter.export(state(database), second.runId(), output)).code();
        assertEquals("DIAGNOSTIC_DESTINATION_EXISTS", rejection);
        assertArrayEquals(original, Files.readAllBytes(output));
        assertTrue(sessions.events(session, ACTOR, 0, 40).stream()
                .anyMatch(event -> INPUT.equals(event.data().path("text").asText())));
    }

    @Test
    void blocksRunsFromDifferentInstallationsWithoutProducingAnArchive() throws Exception {
        var database = work.resolve("state.sqlite");
        var sessions = sessions(database, "different-tenant");
        String session = sessions.create(ACTOR);
        var run = sessions.submit(session, ACTOR, "turn1", INPUT, MODEL_LABEL, MODEL_DIGEST);
        Path output = work.resolve("out.zip");

        String rejection = assertThrows(InstallRejected.class, () -> new RedactedDiagnostics(Clock.systemUTC())
                .export(state(database), run.runId(), output)).code();

        assertEquals("DIAGNOSTIC_RUN_NOT_FOUND", rejection);
        assertFalse(Files.exists(output));
    }

    private static SessionState sessions(Path database, String tenant) throws Exception {
        var app = new BundleVerifier.AppInfo("proof-app", "Proof", 1, "CHAT", "Synthetic", 24, 2);
        return new SessionState(database, tenant, app, RELEASE, Clock.systemUTC());
    }

    private static RuntimeInstaller.MaintenanceState state(Path database) {
        var installed = new RuntimeInstaller.Installation("test-tenant", "proof-app", RELEASE, CONTENT, RELEASE, "lite", 1, true);
        return new RuntimeInstaller.MaintenanceState(installed, database);
    }

    private static String sha(byte[] bytes) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
