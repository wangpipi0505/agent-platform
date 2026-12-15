package cn.agentplatform.monitor.application;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.DiagnosticImportBinding;
import cn.agentplatform.monitor.domain.DiagnosticArchive;
import cn.agentplatform.monitor.infra.DiagnosticSources;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DiagnosticPackageImportTest {
    static final String SIGNER = "customer-key";
    static final String APP = "fixture-app";
    static final String REPORT_ID = "diag_fixture";
    static final String ADMINISTRATOR = "diagnostic-admin";
    static final String OPERATOR = "diagnostic-operator";

    @Test
    void verifiesAnEd25519SignatureOverTheExactBytesAndAllListedMaterials() throws Exception {
        var key = keyPair();
        var archive = zip(materials(report(), key.getPrivate()));
        var parsed = read(archive);
        parsed.verifySignature(key.getPublic());
        assertThat(parsed.archive()).containsExactly(archive);
        assertThat(parsed.report().path("reportId").asText()).isEqualTo(REPORT_ID);
        assertThat(parsed.manifest().path("files").size()).isEqualTo(4);
        var changed = materials(report(), key.getPrivate());
        byte[] manifest = changed.get("manifest.json");
        changed.put("manifest.json", (new String(manifest, UTF_8) + "\n").getBytes(UTF_8));
        var parsedChanged = read(zip(changed));
        rejected(() -> parsedChanged.verifySignature(key.getPublic()), "DIAGNOSTIC_SIGNATURE_INVALID");
    }

    @Test
    void rejectsWholeArchiveAndPerFileDigestChangesAndMissingOrUnlistedMaterials() throws Exception {
        var archive = zip(materials(report(), null));
        rejected(() -> DiagnosticArchive.read(new ByteArrayInputStream(archive), archive.length,
                Digest.sha256("different-package")), "DIAGNOSTIC_ARCHIVE_DIGEST_MISMATCH");
        var material = materials(report(), null);
        material.put("report.md", "changed".getBytes(UTF_8));
        rejectedArchive(material, "DIAGNOSTIC_FILE_DIGEST_MISMATCH");
        material.remove("report.md");
        rejectedArchive(material, "DIAGNOSTIC_MANIFEST_INVALID");
        material = materials(report(), null);
        material.put("logs/unlisted.jsonl", "{}\n".getBytes(UTF_8));
        rejectedArchive(material, "DIAGNOSTIC_MANIFEST_INVALID");
        material.remove("logs/unlisted.jsonl");
        byte[] truncated = Arrays.copyOf(archive, archive.length - 10);
        rejected(() -> read(truncated), "DIAGNOSTIC_ARCHIVE_INVALID");
    }

    @Test
    void rejectsTraversalCaseCollisionsDuplicateFilesAndSymlinkEntries() throws Exception {
        for (String path : List.of("../report.md", "/report.md", "logs/../report.md", "logs\\bad.json",
                "REPORT.JSON", "logs")) {
            var files = materials(report(), null);
            files.put(path, new byte[0]);
            rejectedArchive(files, "DIAGNOSTIC_ARCHIVE_INVALID");
        }
        var material = materials(report(), null);
        var buffer = new ByteArrayOutputStream();
        try (var stream = new ZipArchiveOutputStream(buffer)) {
            for (var file : material.entrySet()) {
                stream.putArchiveEntry(new ZipArchiveEntry(file.getKey()));
                stream.write(file.getValue());
                stream.closeArchiveEntry();
            }
            stream.putArchiveEntry(new ZipArchiveEntry("report.json"));
            stream.write(material.get("report.json"));
            stream.closeArchiveEntry();
        }
        rejected(() -> read(buffer.toByteArray()), "DIAGNOSTIC_ARCHIVE_INVALID");
        var linked = new ByteArrayOutputStream();
        try (var stream = new ZipArchiveOutputStream(linked)) {
            var entry = new ZipArchiveEntry("report.json");
            entry.setUnixMode(UnixStat.LINK_FLAG | 0777);
            stream.putArchiveEntry(entry);
            stream.write("logs/run.jsonl".getBytes(UTF_8));
            stream.closeArchiveEntry();
        }
        rejected(() -> read(linked.toByteArray()), "DIAGNOSTIC_ARCHIVE_INVALID");
    }

    @Test
    void rejectsWhenLocalAndCentralDirectoryNamesDisagree() throws Exception {
        var archive = zip(materials(report(), null));
        assertThat(new String(archive, 30, "report.json".length(), UTF_8)).isEqualTo("report.json");
        archive[30] = 'R';
        rejected(() -> read(archive), "DIAGNOSTIC_ARCHIVE_INVALID");
    }

    @Test
    void boundsEntryCountManifestInflationAndUploadSize() throws Exception {
        var material = materials(report(), null);
        for (int i = 0; i < 64; i++) material.put("logs/extra-" + i + ".json", new byte[0]);
        rejectedArchive(material, "DIAGNOSTIC_ARCHIVE_LIMIT");
        material = materials(report(), null);
        material.put("manifest.json", new byte[256 * 1024 + 1]);
        rejectedArchive(material, "DIAGNOSTIC_ARCHIVE_LIMIT");
        var empty = new ByteArrayInputStream(new byte[0]);
        rejected(() -> DiagnosticArchive.read(empty, (long) DiagnosticImportBinding.MAX_ARCHIVE_BYTES + 1,
                Digest.sha256(new byte[0])), "DIAGNOSTIC_ARCHIVE_LIMIT");
        var inflated = new ByteArrayOutputStream();
        try (var stream = new ZipOutputStream(inflated)) {
            var mib = new byte[1024 * 1024];
            for (int file = 0; file < 3; file++) {
                stream.putNextEntry(new ZipEntry("logs/large-" + file + ".jsonl"));
                for (int block = 0; block < 24; block++) stream.write(mib);
                stream.closeEntry();
            }
        }
        rejected(() -> read(inflated.toByteArray()), "DIAGNOSTIC_ARCHIVE_LIMIT");
    }

    @Test
    void rejectsUnknownDuplicateAndContradictorySchemaFields() throws Exception {
        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                report -> report.put("createdAt", "not-a-date"),
                report -> report.put("source", "platform"),
                report -> report.put("unexpectedField", true),
                report -> report.withObject("/environment/fingerprint").put("invalid", "embedded" + (char) 0 + "nul"))) {
            var report = report();
            mutation.accept(report);
            rejectedArchive(materials(report, null), "DIAGNOSTIC_REPORT_INVALID");
        }
        var files = materials(report(), null);
        String original = new String(files.get("manifest.json"), UTF_8);
        files.put("manifest.json", ("{\"schemaVersion\":1," + original.substring(1)).getBytes(UTF_8));
        rejectedArchive(files, "DIAGNOSTIC_MANIFEST_INVALID");
        files = materials(report(), null);
        var manifest = (ObjectNode) Json.read(new String(files.get("manifest.json"), UTF_8));
        manifest.put("reportId", "different_report");
        files.put("manifest.json", Json.write(manifest).getBytes(UTF_8));
        rejectedArchive(files, "DIAGNOSTIC_MANIFEST_INVALID");
    }

    @Test
    void damagedSignedMaterialCannotFallBackToUnsigned() throws Exception {
        var material = materials(report(), keyPair().getPrivate());
        material.remove("manifest.sig");
        rejectedArchive(material, "DIAGNOSTIC_SIGNATURE_INVALID");
        material = materials(report(), null);
        material.put("manifest.sig", new byte[64]);
        rejectedArchive(material, "DIAGNOSTIC_SIGNATURE_INVALID");
    }

    @Test
    void samePublicKeyCannotIdentifyTwoDistinctSources(@TempDir Path temporary) throws Exception {
        var key = keyPair();
        var file = temporary.resolve("sources.json");
        Files.writeString(file, Json.write(Map.of("schemaVersion", 1, "sources", List.of(
                registrySource("tenant-a", "source-a", true, List.of(registryKey(SIGNER, key))),
                registrySource("tenant-b", "source-b", true, List.of(registryKey("alias-for-same-key", key)))))));
        assertThatThrownBy(() -> new DiagnosticSources(file.toString()))
                .isInstanceOf(IllegalStateException.class).hasMessage("DIAGNOSTIC_SOURCE_CONFIG_INVALID");
    }

    @Test
    void emptySourcePermissionsDoNotInheritDirectoryPrivileges(@TempDir Path temporary) throws Exception {
        var file = temporary.resolve("sources.json");
        Files.writeString(file, Json.write(Map.of("schemaVersion", 1, "sources", List.of(
                Map.of("tenantId", "tenant-a", "sourceId", "source-a", "appCodes", List.of(APP))))));
        var sources = new DiagnosticSources(file.toString());
        var actor = new Actor("tenant-a", ADMINISTRATOR, Set.of("ADMIN", "DIAGNOSTIC_ADMIN"), Map.of());
        rejected(() -> sources.require(actor, "source-a"), "DIAGNOSTIC_ROLE_REQUIRED");
    }

    static KeyPair keyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    static Map<String, Object> registrySource(String tenant, String source, boolean allowUnsigned,
                                              List<Map<String, String>> keys) {
        return Map.of("tenantId", tenant, "sourceId", source, "appCodes", List.of(APP, "host-fixture", "um-assistant", "proof-app"),
                "administrators", List.of(ADMINISTRATOR), "operators", List.of(OPERATOR),
                "allowUnsigned", allowUnsigned, "signingKeys", keys);
    }

    static Map<String, String> registryKey(String keyId, KeyPair key) {
        return Map.of("keyId", keyId, "publicKey", Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
    }

    static ObjectNode report() {
        var report = Json.object().put("schemaVersion", 1).put("source", "standalone")
                .put("reportId", REPORT_ID).put("createdAt", "2026-12-15T00:00:00Z");
        report.putObject("app").put("appCode", APP).put("releaseId", "sha256:" + Digest.sha256("release"))
                .put("contentDigest", "sha256:" + Digest.sha256("content"));
        report.putObject("runtime").put("profile", "lite").put("version", "1");
        report.putObject("environment").putObject("fingerprint").put("mode", "standalone");
        report.putObject("run").put("runId", "r_diagnostic_fixture").put("status", "FAILED");
        report.putObject("error").put("code", "MODEL_AUTH_FAILED").put("category", "AUTH")
                .putObject("location").put("httpStatus", 401);
        return report;
    }

    static Map<String, byte[]> materials(ObjectNode report, PrivateKey key) throws Exception {
        var material = new LinkedHashMap<String, byte[]>();
        material.put("report.json", Json.write(report).getBytes(UTF_8));
        material.put("report.md", "# Fixture\n".getBytes(UTF_8));
        material.put("logs/run.jsonl", "{\"event\":\"turn/end\"}\n".getBytes(UTF_8));
        material.put("config/runtime.json", "{\"profile\":\"lite\"}\n".getBytes(UTF_8));
        var manifest = Json.object().put("schemaVersion", 1).put("kind", "diagnostic")
                .put("profile", "redacted").put("reportId", report.path("reportId").textValue());
        var files = manifest.putArray("files");
        material.forEach((name, bytes) -> files.addObject().put("path", name).put("size", bytes.length)
                .put("sha256", "sha256:" + Digest.sha256(bytes)));
        if (key != null) manifest.putObject("signature").put("algorithm", "Ed25519")
                .put("keyId", SIGNER).put("path", "manifest.sig");
        byte[] manifestBytes = Json.write(manifest).getBytes(UTF_8);
        material.put("manifest.json", manifestBytes);
        if (key != null) {
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(manifestBytes);
            material.put("manifest.sig", signer.sign());
        }
        return material;
    }

    static byte[] zip(Map<String, byte[]> materials) throws Exception {
        return packed(materials, List.copyOf(materials.keySet()));
    }

    static byte[] repack(Map<String, byte[]> materials) throws Exception {
        var names = new ArrayList<>(materials.keySet());
        java.util.Collections.reverse(names);
        return packed(materials, names);
    }

    private static byte[] packed(Map<String, byte[]> materials, List<String> names) throws Exception {
        var output = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(output)) {
            for (String path : names) {
                var entry = new ZipEntry(path);
                entry.setTime(0);
                zip.putNextEntry(entry);
                zip.write(materials.get(path));
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }

    static DiagnosticArchive.Parsed read(byte[] bytes) {
        return DiagnosticArchive.read(new ByteArrayInputStream(bytes), bytes.length, Digest.sha256(bytes));
    }

    private static void rejectedArchive(Map<String, byte[]> materials, String code) throws Exception {
        byte[] archive = zip(materials);
        rejected(() -> read(archive), code);
    }

    private static void rejected(Runnable value, String code) {
        assertThatThrownBy(value::run).isInstanceOfSatisfying(PlatformException.class,
                failure -> assertThat(failure.code()).isEqualTo(code));
    }
}
