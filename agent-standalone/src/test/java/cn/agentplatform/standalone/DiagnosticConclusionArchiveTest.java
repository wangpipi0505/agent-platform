package cn.agentplatform.standalone;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticConclusionArchiveTest {
    private static final String CONCLUSION_ID = "dc_" + "f".repeat(32);
    private static final String REPORT_ID = "diag_local";
    private static final String RUN_ID = "r_local";
    private static final String APP = "diagnostic-fixture";
    private static final String KEY_ID = "platform-support";
    private static final String RELEASE = "sha256:" + "1".repeat(64);
    private static final String CONTENT = "sha256:" + "2".repeat(64);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC);

    @TempDir Path temporary;
    private RuntimeInstaller.Installation installation;
    private DiagnosticStore store;
    private KeyPair key;
    private Path publicKey;
    private Path original;
    private byte[] manifest;

    @BeforeEach
    void prepare() throws Exception {
        installation = new RuntimeInstaller.Installation("tenant", APP, RELEASE, CONTENT,
                "sha256:" + "3".repeat(64), "lite", 1, false);
        store = new DiagnosticStore(temporary, installation,
                new DiagnosticPolicy.Limits(true, 30, 1024 * 1024, 16L * 1024 * 1024), CLOCK);
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        publicKey = temporary.resolve("platform.pub");
        Files.writeString(publicKey, Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
        original = temporary.resolve("diagnostic.zip");
        var report = DiagnosticPolicy.JSON.createObjectNode().put("schemaVersion", 1).put("source", "standalone")
                .put("reportId", REPORT_ID).put("createdAt", CLOCK.instant().toString());
        report.putObject("app").put("appCode", APP).put("releaseId", RELEASE).put("contentDigest", CONTENT);
        report.putObject("runtime").put("profile", "lite").put("version", "1");
        report.putObject("environment").putObject("fingerprint").put("mode", "standalone");
        report.putObject("run").put("runId", RUN_ID).put("status", "FAILED");
        var proof = DiagnosticPolicy.JSON.createObjectNode().put("schemaVersion", 1).put("kind", "diagnostic")
                .put("profile", "redacted").put("reportId", REPORT_ID);
        var files = new LinkedHashMap<String, byte[]>();
        files.put("report.json", DiagnosticPolicy.JSON.writeValueAsBytes(report));
        files.put("report.md", "# Diagnostic fixture\n".getBytes(UTF_8));
        manifest = withFiles(proof, files);
        files.put("manifest.json", manifest);
        Files.write(original, zip(files));
        store.audit(REPORT_ID, RUN_ID, "redacted", null, "EXPORTED");
    }

    @Test
    void verifiesOriginalReferenceArchivesAtomicallyAndShowsOnlySignedContents() throws Exception {
        store.exported(REPORT_ID);
        var received = temporary.resolve("conclusion.zip");
        var businessFile = Files.writeString(temporary.resolve("business-state.fixture"), "keep");
        byte[] readOnlyAudit = Files.readAllBytes(temporary.resolve("diagnostic-evidence.sqlite"));
        Files.write(received, signed(conclusion()));
        var accepted = DiagnosticConclusionArchive.archive(temporary, installation, store, received, original, publicKey, KEY_ID);
        assertEquals(CONCLUSION_ID, accepted.conclusionId());
        assertEquals(REPORT_ID, accepted.reportId());
        assertFalse(accepted.duplicate());
        var selected = DiagnosticConclusionArchive.show(temporary, CONCLUSION_ID, publicKey, KEY_ID);
        assertEquals("CONFIRMED", selected.path("assessment").textValue());
        assertEquals("OPS-40", selected.path("workOrderRef").textValue());
        assertTrue(DiagnosticConclusionArchive.archive(temporary, installation, store, received, original, publicKey, KEY_ID)
                .duplicate());
        assertArrayEquals(Files.readAllBytes(received),
                Files.readAllBytes(temporary.resolve("diagnostic-conclusions").resolve(CONCLUSION_ID + ".zip")));
        assertArrayEquals(readOnlyAudit, Files.readAllBytes(temporary.resolve("diagnostic-evidence.sqlite")));
        assertEquals("keep", Files.readString(businessFile));
    }

    @Test
    void rejectsFailedLocalExportDifferentRunAndDifferentOriginalArchive() throws Exception {
        var received = Files.write(temporary.resolve("conclusion.zip"), signed(conclusion()));
        var missing = assertThrows(InstallRejected.class,
                () -> DiagnosticConclusionArchive.archive(temporary, installation, store, received, original, publicKey, KEY_ID));
        assertEquals("DIAGNOSTIC_CONCLUSION_REFERENCE_MISMATCH", missing.code());
        store.exported(REPORT_ID);
        var changed = conclusion();
        changed.withObject("/report").put("runId", "r_other");
        Files.write(received, signed(changed));
        var mismatch = assertThrows(InstallRejected.class,
                () -> DiagnosticConclusionArchive.archive(temporary, installation, store, received, original, publicKey, KEY_ID));
        assertEquals("DIAGNOSTIC_CONCLUSION_REFERENCE_MISMATCH", mismatch.code());
        var wrongArchive = conclusion();
        wrongArchive.withObject("/report").put("archiveSha256", "sha256:" + "0".repeat(64));
        Files.write(received, signed(wrongArchive));
        var archiveMismatch = assertThrows(InstallRejected.class,
                () -> DiagnosticConclusionArchive.archive(temporary, installation, store, received, original, publicKey, KEY_ID));
        assertEquals("DIAGNOSTIC_CONCLUSION_REFERENCE_MISMATCH", archiveMismatch.code());
        assertFalse(Files.exists(temporary.resolve("diagnostic-conclusions")));
    }

    @Test
    void requiresTrustedKeyAndRejectsChangedConclusionBytes() throws Exception {
        store.exported(REPORT_ID);
        var files = signedFiles(conclusion());
        var archived = Files.write(temporary.resolve("conclusion.zip"), zip(files));
        var untrusted = assertThrows(InstallRejected.class,
                () -> DiagnosticConclusionArchive.archive(temporary, installation, store, archived, original, publicKey, "wrong-key"));
        assertEquals("DIAGNOSTIC_CONCLUSION_SIGNATURE_INVALID", untrusted.code());
        byte[] changed = files.get("conclusion.md");
        changed[0] ^= 1;
        Files.write(archived, zip(files));
        var tampered = assertThrows(InstallRejected.class,
                () -> DiagnosticConclusionArchive.archive(temporary, installation, store, archived, original, publicKey, KEY_ID));
        assertEquals("DIAGNOSTIC_CONCLUSION_INVALID", tampered.code());
        assertFalse(Files.exists(temporary.resolve("diagnostic-conclusions")));
    }

    @Test
    void keepsFirstVerifiedArchiveWhenTheSameConclusionIdHasDifferentBytes() throws Exception {
        store.exported(REPORT_ID);
        Path archive = temporary.resolve("conclusion.zip");
        byte[] first = signed(conclusion());
        Files.write(archive, first);
        DiagnosticConclusionArchive.archive(temporary, installation, store, archive, original, publicKey, KEY_ID);
        var changed = conclusion().put("note", "different signed note");
        Files.write(archive, signed(changed));
        var conflict = assertThrows(InstallRejected.class,
                () -> DiagnosticConclusionArchive.archive(temporary, installation, store, archive, original, publicKey, KEY_ID));
        assertEquals("DIAGNOSTIC_CONCLUSION_CONFLICT", conflict.code());
        assertArrayEquals(first, Files.readAllBytes(temporary.resolve("diagnostic-conclusions").resolve(CONCLUSION_ID + ".zip")));
    }

    private ObjectNode conclusion() throws Exception {
        var value = DiagnosticPolicy.JSON.createObjectNode().put("schemaVersion", 1).put("kind", "diagnostic-conclusion")
                .put("conclusionId", CONCLUSION_ID).put("importId", "di_" + "e".repeat(32)).put("revision", 1)
                .put("createdAt", CLOCK.instant().toString()).put("rulesVersion", "1.0.0").put("assessment", "CONFIRMED")
                .putNull("candidateCode").put("note", "confirmed by support").put("workOrderRef", "OPS-40");
        value.putObject("report").put("reportId", REPORT_ID).put("runId", RUN_ID).put("appCode", APP)
                .put("releaseId", RELEASE).put("contentDigest", CONTENT).put("manifestSha256", DiagnosticPolicy.digest(manifest))
                .put("archiveSha256", DiagnosticPolicy.digest(Files.readAllBytes(original)));
        value.putArray("candidates");
        return value;
    }

    private byte[] signed(ObjectNode conclusion) throws Exception {
        return zip(signedFiles(conclusion));
    }

    private Map<String, byte[]> signedFiles(ObjectNode conclusion) throws Exception {
        var files = new LinkedHashMap<String, byte[]>();
        files.put("conclusion.json", DiagnosticPolicy.JSON.writeValueAsBytes(conclusion));
        files.put("conclusion.md", "# Conclusion\n".getBytes(UTF_8));
        var manifest = DiagnosticPolicy.JSON.createObjectNode().put("schemaVersion", 1).put("kind", "diagnostic-conclusion")
                .put("conclusionId", CONCLUSION_ID);
        manifest.putObject("signature").put("algorithm", "Ed25519").put("keyId", KEY_ID).put("path", "manifest.sig");
        byte[] bytes = withFiles(manifest, files);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(bytes);
        files.put("manifest.json", bytes);
        files.put("manifest.sig", signer.sign());
        return files;
    }

    private static byte[] withFiles(ObjectNode manifest, Map<String, byte[]> files) throws Exception {
        var entries = manifest.putArray("files");
        files.forEach((path, raw) -> entries.addObject().put("path", path).put("size", raw.length)
                .put("sha256", DiagnosticPolicy.digest(raw)));
        return DiagnosticPolicy.JSON.writeValueAsBytes(manifest);
    }

    private static byte[] zip(Map<String, byte[]> files) throws Exception {
        var out = new ByteArrayOutputStream();
        RedactedDiagnostics.zip(out, files);
        return out.toByteArray();
    }
}
