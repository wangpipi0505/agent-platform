package cn.agentplatform.bundle;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BundleVerificationTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final String PLATFORM_SHA = "a".repeat(64);
    private static final String SEMANTIC_SHA = "b".repeat(64);
    private static final String DATASET_SHA = "c".repeat(64);
    @TempDir Path delivery;
    private Path content;
    private Path sidecar;
    private ObjectNode manifest;
    private ReleaseTrust trust;
    private KeyPair publishing;
    private Path rootFile;
    private Path trustFile;
    private Path trustSignature;

    @BeforeEach
    void prepareContentAndTrust() throws Exception {
        content = Files.createDirectory(delivery.resolve("content"));
        sidecar = Files.writeString(delivery.resolve("material.txt"), "private test fixture");
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var root = generator.generateKeyPair();
        publishing = generator.generateKeyPair();
        String expires = NOW.plusSeconds(3600).toString();
        var key = BundleJson.object().put("keyId", "publication").put("algorithm", "Ed25519")
                .put("fingerprint", ReleaseTrust.fingerprint(publishing.getPublic()));
        var list = BundleJson.object().put("version", 6).put("notBefore", NOW.toString()).put("expiresAt", expires);
        list.putArray("keys").add(key.deepCopy().put("publicKey",
                java.util.Base64.getEncoder().encodeToString(publishing.getPublic().getEncoded()))
                .put("notBefore", NOW.toString()).put("notAfter", expires).put("status", "ACTIVE"));
        byte[] canonicalTrust = BundleJson.canonicalize(list);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(root.getPrivate());
        signer.update(canonicalTrust);
        byte[] rootSignature = signer.sign();
        trust = ReleaseTrust.read(canonicalTrust, rootSignature, root.getPublic());
        rootFile = Files.writeString(delivery.resolve("root.pub"),
                java.util.Base64.getEncoder().encodeToString(root.getPublic().getEncoded()));
        trustFile = Files.write(delivery.resolve("release-trust.json"), canonicalTrust);
        trustSignature = Files.write(delivery.resolve("release-trust.sig"), rootSignature);

        manifest = BundleJson.object().put("schemaVersion", 1).put("appCode", "proof-app")
                .put("appName", "Proof").put("createdAt", NOW.toString()).put("createdBy", "test");
        manifest.putObject("source").put("versionNo", 3).put("publishRequestNo", "v1")
                .put("candidateSha256", PLATFORM_SHA).put("semanticDigest", SEMANTIC_SHA);
        manifest.putObject("runtime").put("profile", "lite").put("minVersion", "1.0.0").put("maxVersion", "1.x")
                .putArray("requiredCapabilities").add("chat").add("tool.http");
        var runtimePolicy = manifest.putObject("runtimePolicy").put("planMode", "confirm");
        runtimePolicy.putObject("session").put("ttlHours", 24).put("maxConcurrent", 20);
        manifest.putArray("secrets").add("MODEL_API_KEY");
        var diagnostics = manifest.putObject("diagnostics").put("retentionDays", 30).put("defaultExport", "redacted");
        diagnostics.putObject("fieldClassification");
        var smoke = manifest.putObject("smoke");
        smoke.putArray("cases").addObject().put("id", "check").put("path", "smoke/check.json");
        String materialDigest = BundleJson.digest(Files.readAllBytes(sidecar));
        manifest.putArray("artifacts").addObject().put("artifactId", "material").put("type", "file")
                .put("contentDigest", materialDigest).put("sha256", materialDigest)
                .putObject("location").put("kind", "sidecar").put("path", "material.txt");
        manifest.set("signature", key);

        file("app/definition.json", "{}");
        file("prompts/system.json", "{\"body\":\"Synthetic signed prompt\"}");
        file("models/requirements.json", "{\"slots\":[{\"slotId\":\"primary\",\"requiredCapabilities\":[\"chat\",\"tools\"]}]}");
        file("policies/runtime-policy.json", runtimePolicy.toString());
        file("diagnostics/config.json", diagnostics.toString());
        file("smoke/manifest.json", smoke.toString());
        file("smoke/check.json", "{\"mock\":true,\"inputs\":{},\"expected\":{}}");
        file("evals/baseline/dataset.json", "{\"datasetSha256\":\"" + DATASET_SHA + "\",\"cases\":[{}]}");
        file("evals/reports/platform.json", "{\"status\":\"ACCEPTED\",\"reportId\":\"ev-1\",\"appCode\":\"proof-app\","
                + "\"candidateSha256\":\"" + PLATFORM_SHA + "\",\"semanticDigest\":\"" + SEMANTIC_SHA
                + "\",\"datasetSha256\":\"" + DATASET_SHA + "\"}");
        file("sbom/dependencies.json", "{}");
        var digest = BundleWriter.contentDigest(content, BundleJson.canonicalize(manifest));
        file("evals/reports/export.json", "{\"status\":\"PASSED\",\"profile\":\"lite\",\"contentDigest\":\"" + digest + "\"}");
    }

    @Test
    void archivesAndVerifiesTheSameReleaseForBothProfiles() throws Exception {
        Path archive = write("release.tar.zst");
        var lite = verify(archive, null, null);
        var full = verify(archive, "full", lite.archiveSha256());
        assertEquals(lite.releaseId(), full.releaseId());
        assertEquals(lite.contentDigest(), full.contentDigest());
        assertEquals("lite", lite.profile());
        assertEquals("full", full.profile());
        assertEquals(6, full.trustVersion());
        assertEquals(BundleJson.digest(Files.readAllBytes(archive)), lite.archiveSha256());
        assertEquals("BUNDLE_ARCHIVE_DIGEST_MISMATCH", reject(() -> verify(archive, null, "sha256:" + "0".repeat(64))));
    }

    @Test
    void signedContentAndSidecarsAreCheckedAgainstBytes() throws Exception {
        Path archive = write("release.tar.zst");
        var verified = BundleVerifier.verifyDelivery(archive, delivery, trust, NOW, null, "1.0.0", null);
        assertEquals("proof-app", verified.appCode());
        assertEquals(java.util.List.of("material.txt"), verified.sidecarPaths());
        assertEquals(verify(archive, null, null), verified.result());
        var loaded = BundleVerifier.verifyForRuntime(archive, delivery, trust, NOW, null, "1.0.0", null);
        assertEquals("Synthetic signed prompt", loaded.app().systemPrompt());
        var changed = entries(archive);
        changed.put("app/definition.json", "[]".getBytes(UTF_8));
        Path tampered = makeArchive("tampered.tar.zst", changed);
        assertEquals("BUNDLE_FILE_MISMATCH", reject(() -> verify(tampered, null, null)));

        changed = entries(archive);
        changed.remove("smoke/check.json");
        Path missing = makeArchive("missing.tar.zst", changed);
        assertEquals("BUNDLE_FILE_MISSING", reject(() -> verify(missing, null, null)));

        Files.writeString(sidecar, "changed");
        assertEquals("BUNDLE_ARTIFACT_MISMATCH", reject(() -> verify(archive, null, null)));
    }

    @Test
    void rejectsNonportableArchivePathsBeforeFileUse() throws Exception {
        Path archive = makeArchive("invalid-path.tar.zst", Map.of("../outside.txt", new byte[0]));
        assertEquals("BUNDLE_PATH_INVALID", reject(() -> verify(archive, null, null)));
        Path duplicates = delivery.resolve("duplicate.tar.zst");
        try (var tar = new TarArchiveOutputStream(new ZstdOutputStream(Files.newOutputStream(duplicates)))) {
            add(tar, "app/definition.json", "{}".getBytes(UTF_8));
            add(tar, "app/definition.json", "{}".getBytes(UTF_8));
        }
        assertEquals("BUNDLE_DUPLICATE_ENTRY", reject(() -> verify(duplicates, null, null)));
    }

    @Test
    void rejectsAReportFromAnotherCandidateBeforePublishingTheArchive() throws Exception {
        Path report = content.resolve("evals/reports/platform.json");
        Files.writeString(report, Files.readString(report).replace(PLATFORM_SHA, "d".repeat(64)));
        Path output = delivery.resolve("invalid-source.tar.zst");
        assertEquals("BUNDLE_REPORT_MISMATCH", reject(() -> write(output.getFileName().toString())));
        assertFalse(Files.exists(output));
    }

    @Test
    void cliLoadsPersistedTrustAndPrintsVerifiedReleaseReceipt() throws Exception {
        Path archive = write("release.tar.zst");
        String state = delivery.resolve("trusted").toString();
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        try (var out = new PrintStream(output); var err = new PrintStream(errors)) {
            var clock = Clock.fixed(NOW, ZoneOffset.UTC);
            assertEquals(0, BundleCli.run(new String[]{"bundle", "trust-update",
                    "--trust-root", rootFile.toString(), "--trust-state", state,
                    "--trust-list", trustFile.toString(), "--trust-signature", trustSignature.toString()}, out, err, clock));
            output.reset();
            assertEquals(0, BundleCli.run(new String[]{"bundle", "verify", "--bundle", archive.toString(),
                    "--trust-root", rootFile.toString(), "--trust-state", state}, out, err, clock));
        }
        var result = BundleJson.parse(output.toByteArray());
        assertEquals(verify(archive, null, null).releaseId(), result.path("releaseId").asText());
        assertEquals(0, errors.size());
    }

    private BundleVerifier.Result verify(Path archive, String profile, String sha) throws IOException {
        return BundleVerifier.verify(archive, delivery, trust, NOW, profile, "1.0.0", sha);
    }

    private Path write(String name) throws IOException {
        Path output = delivery.resolve(name);
        BundleWriter.write(content, output, BundleJson.canonicalize(manifest), trust, publishing.getPrivate(), NOW,
                "1.0.0");
        return output;
    }

    private void file(String path, String body) throws IOException {
        Path target = content.resolve(path);
        Files.createDirectories(target.getParent());
        Files.writeString(target, body);
    }

    private Map<String, byte[]> entries(Path archive) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (var tar = new TarArchiveInputStream(new ZstdInputStream(Files.newInputStream(archive)))) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) entries.put(entry.getName(), tar.readAllBytes());
        }
        return entries;
    }

    private Path makeArchive(String name, Map<String, byte[]> entries) throws IOException {
        Path output = delivery.resolve(name);
        try (var tar = new TarArchiveOutputStream(new ZstdOutputStream(Files.newOutputStream(output)))) {
            for (var e : entries.entrySet()) add(tar, e.getKey(), e.getValue());
        }
        return output;
    }

    private static void add(TarArchiveOutputStream tar, String name, byte[] bytes) throws IOException {
        var entry = new TarArchiveEntry(name);
        entry.setSize(bytes.length);
        tar.putArchiveEntry(entry);
        tar.write(bytes);
        tar.closeArchiveEntry();
    }

    private static String reject(org.junit.jupiter.api.function.Executable operation) {
        return assertThrows(BundleRejectedException.class, operation).code();
    }
}
