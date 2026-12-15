package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.agentplatform.bundle.BundleVerifier;
import cn.agentplatform.bundle.BundleWriter;
import cn.agentplatform.bundle.ReleaseTrust;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeInstallerTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path work;
    private KeyPair publishing;
    private ReleaseTrust trust;
    private RuntimeInstaller installer;
    private Path runtime;

    record Delivery(Path archive, BundleVerifier.Result verified) {}

    @BeforeEach
    void initializeSigners() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var root = generator.generateKeyPair();
        publishing = generator.generateKeyPair();
        String ends = NOW.plusSeconds(3600).toString();
        var key = JSON.createObjectNode().put("keyId", "release").put("algorithm", "Ed25519")
                .put("publicKey", Base64.getEncoder().encodeToString(publishing.getPublic().getEncoded()))
                .put("fingerprint", ReleaseTrust.fingerprint(publishing.getPublic()))
                .put("status", "ACTIVE").put("notBefore", NOW.toString()).put("notAfter", ends);
        var list = JSON.createObjectNode().put("expiresAt", ends).put("notBefore", NOW.toString()).put("version", 1);
        // These fields and the key use lexicographic JSON ordering for the root signature.
        var entries = new java.util.TreeMap<String, Object>(JSON.convertValue(key, Map.class));
        list.putArray("keys").add(JSON.valueToTree(entries));
        byte[] canonical = JSON.writeValueAsBytes(new java.util.TreeMap<String, Object>(JSON.convertValue(list, Map.class)));
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(root.getPrivate());
        signature.update(canonical);
        byte[] trustSignature = signature.sign();
        trust = ReleaseTrust.read(canonical, trustSignature, root.getPublic());
        var rootPub = Files.writeString(work.resolve("root.pub"),
                Base64.getEncoder().encodeToString(root.getPublic().getEncoded()));
        runtime = work.resolve("runtime");
        installer = new RuntimeInstaller(new InstallConfiguration("test-tenant", runtime,
                rootPub, work.resolve("trust"), "lite"), Clock.fixed(NOW, ZoneOffset.UTC));
        installer.updateTrust(Files.write(work.resolve("trust.json"), canonical),
                Files.write(work.resolve("trust.sig"), trustSignature));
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

    private RuntimeInstaller.Installation install(Delivery delivery) throws Exception {
        return installer.install(delivery.archive(), delivery.archive().getParent(), "lite",
                delivery.verified().releaseId(), delivery.verified().archiveSha256());
    }

    private Delivery delivery(String app) throws Exception {
        var root = Files.createDirectory(work.resolve(app));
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
        manifest.putObject("source").put("versionNo", 1).put("publishRequestNo", "fixture")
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
        manifest.putObject("signature").put("keyId", "release").put("algorithm", "Ed25519")
                .put("fingerprint", ReleaseTrust.fingerprint(publishing.getPublic()));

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
                trust, publishing.getPrivate(), NOW, "1.0.0"));
    }

    private static void file(Path root, String name, JsonNode content) throws Exception {
        var path = root.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, JSON.writeValueAsString(content), StandardCharsets.UTF_8);
    }
}
