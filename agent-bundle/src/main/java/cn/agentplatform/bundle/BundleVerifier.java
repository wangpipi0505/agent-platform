package cn.agentplatform.bundle;

import static cn.agentplatform.bundle.BundleFiles.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;

/** 只读校验交付归档或已暂存的目录。验证阶段不解包到激活目录。 */
public final class BundleVerifier {
    public record Result(String releaseId, String contentDigest, String archiveSha256, String profile,
                         long trustVersion) {}

    private BundleVerifier() {}

    public static Result verify(Path bundle, Path deliveryRoot, ReleaseTrust trust,
                                Instant trustedTime, String targetProfile, String runtimeVersion,
                                String expectedArchiveDigest) throws IOException {
        return verifyDelivery(bundle, deliveryRoot, trust, trustedTime, targetProfile, runtimeVersion,
                expectedArchiveDigest).result();
    }

    public record AppInfo(String code, String displayName, int versionNo, String type, String systemPrompt,
                          int ttlHours, int maxConcurrent) {}

    public record SkillIdentity(String code, int version, String sha256) {
        public String planReference() {
            return "skill:" + code + "@" + version + "#" + sha256.substring("sha256:".length());
        }
    }

    public record VerifiedDelivery(Result result, AppInfo app, List<String> sidecarPaths, BundleModels models,
                                   Map<String, JsonNode> enabledSkills, String planMode, JsonNode diagnosticSettings,
                                   Map<String, SkillIdentity> skillIdentities, JsonNode frozenDefinition) {
        public String appCode() {
            return app.code();
        }
        public VerifiedDelivery {
            sidecarPaths = List.copyOf(sidecarPaths);
            enabledSkills = Map.copyOf(enabledSkills);
            diagnosticSettings = diagnosticSettings.deepCopy();
            skillIdentities = Map.copyOf(skillIdentities);
            frozenDefinition = frozenDefinition.deepCopy();
        }
        @Override
        public JsonNode diagnosticSettings() {
            return diagnosticSettings.deepCopy();
        }
        @Override
        public JsonNode frozenDefinition() {
            return frozenDefinition.deepCopy();
        }
    }

    /** Provides only signed deployment metadata after completing the same checks as verify. */
    public static VerifiedDelivery verifyDelivery(Path bundle, Path deliveryRoot, ReleaseTrust trust,
            Instant trustedTime, String targetProfile, String runtimeVersion, String expectedArchiveDigest)
            throws IOException {
        return verify(bundle, deliveryRoot, trust, trustedTime, targetProfile, runtimeVersion, expectedArchiveDigest, false);
    }

    public static VerifiedDelivery verifyForRuntime(Path bundle, Path deliveryRoot, ReleaseTrust trust,
            Instant trustedTime, String targetProfile, String runtimeVersion, String expectedArchiveDigest)
            throws IOException {
        return verify(bundle, deliveryRoot, trust, trustedTime, targetProfile, runtimeVersion, expectedArchiveDigest, true);
    }

    private static VerifiedDelivery verify(Path bundle, Path deliveryRoot, ReleaseTrust trust,
            Instant trustedTime, String targetProfile, String runtimeVersion, String expectedArchiveDigest,
            boolean runtimeMaterials) throws IOException {
        var inventory = BundleFiles.read(bundle, runtimeMaterials);
        if (expectedArchiveDigest != null && !expectedArchiveDigest.equals(inventory.archiveDigest())) {
            throw new BundleRejectedException("BUNDLE_ARCHIVE_DIGEST_MISMATCH", "Archive SHA-256 does not match");
        }
        byte[] bytes = inventory.file(MANIFEST).document();
        String releaseId = trust.verifyBundle(bytes, inventory.file(SIGNATURE).document(), trustedTime);
        var manifest = BundleJson.parse(bytes);
        BundleSchemas.requireManifest(manifest);
        String profile = BundleRuntime.requireCompatible(manifest.path("runtime"), targetProfile, runtimeVersion);
        verifyFiles(manifest.path("files"), inventory);
        var sidecars = verifyArtifacts(manifest.path("artifacts"), inventory, deliveryRoot);
        String digest = BundleContentDigest.calculate(manifest);
        if (!digest.equals(manifest.path("contentDigest").textValue())) {
            throw new BundleRejectedException("BUNDLE_CONTENT_DIGEST_MISMATCH", "Bundle contentDigest does not match");
        }
        var models = verifyDocuments(manifest, inventory, digest);
        var result = new Result(releaseId, digest, inventory.archiveDigest(), profile, trust.version());
        var session = manifest.path("runtimePolicy").path("session");
        var definition = BundleJson.parse(inventory.file(DEFINITION).document());
        verifyDocumentTools(manifest, inventory, definition);
        var promptFile = inventory.files().get(SYSTEM_PROMPT);
        String prompt = !runtimeMaterials || promptFile == null ? ""
                : BundleJson.parse(promptFile.document()).path("body").asText("");
        var app = new AppInfo(manifest.path("appCode").textValue(), manifest.path("appName").textValue(),
                manifest.path("source").path("versionNo").intValue(), definition.path("type").asText(""),
                prompt, session.path("ttlHours").intValue(), session.path("maxConcurrent").intValue());
        Map<String, JsonNode> skills = new LinkedHashMap<>();
        Map<String, SkillIdentity> skillIdentities = new LinkedHashMap<>();
        if (runtimeMaterials) {
            for (JsonNode ref : definition.path("config").path("skillRefs")) {
                if (!ref.path("enabled").asBoolean(true)) continue;
                String code = ref.path("code").asText();
                var version = ref.path("version");
                if (!code.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}") || !version.isIntegralNumber()
                        || !version.canConvertToInt() || version.intValue() < 1) {
                    throw new BundleRejectedException("BUNDLE_DEFINITION_INVALID", "Invalid frozen tool declaration");
                }
                var content = inventory.file("skills/" + code + ".json");
                if (skills.putIfAbsent(code, BundleJson.parse(content.document())) != null) {
                    throw new BundleRejectedException("BUNDLE_DEFINITION_INVALID", "Duplicate frozen tool declaration");
                }
                skillIdentities.put(code, new SkillIdentity(code, version.intValue(), content.digest()));
            }
        }
        return new VerifiedDelivery(result, app, sidecars, models, skills,
                manifest.path("runtimePolicy").path("planMode").asText(), manifest.path("diagnostics"),
                skillIdentities, definition);
    }

    private static void verifyDocumentTools(JsonNode manifest, Inventory inventory, JsonNode definition) {
        boolean enabled = false;
        for (var ref : definition.path("config").path("skillRefs")) {
            String code = ref.path("code").asText();
            if (!PortableDocumentTool.supports(code)) continue;
            var contract = BundleJson.parse(inventory.file("skills/" + code + ".json").document());
            PortableDocumentTool.validate(code, contract, ref);
            enabled |= ref.path("enabled").asBoolean(true);
        }
        boolean declared = false;
        for (var capability : manifest.path("runtime").path("requiredCapabilities")) {
            declared |= PortableDocumentTool.CAPABILITY.equals(capability.asText());
        }
        if (enabled != declared) throw new BundleRejectedException("BUNDLE_DOCUMENT_CONTRACT_INVALID",
                "The signed document capability and enabled DOCX tools must agree");
    }

    private static void verifyFiles(JsonNode files, Inventory inventory) {
        var listed = BundleContentDigest.index(files, "path");
        String previous = null;
        for (JsonNode expected : files) {
            String path = expected.path("path").textValue();
            requirePath(path);
            if (previous != null && BundleJson.compareUtf8(previous, path) >= 0) {
                throw new BundleRejectedException("BUNDLE_FILE_ORDER_INVALID", "Bundle file paths are not UTF-8 sorted");
            }
            previous = path;
            var data = inventory.file(path);
            if (data.size() != expected.path("size").longValue()
                    || !data.digest().equals(expected.path("sha256").textValue())) {
                throw new BundleRejectedException("BUNDLE_FILE_MISMATCH", "Bundle file does not match its manifest: " + path);
            }
        }
        for (String path : inventory.files().keySet()) {
            if (!MANIFEST.equals(path) && !SIGNATURE.equals(path) && !listed.containsKey(path)) {
                throw new BundleRejectedException("BUNDLE_UNLISTED_FILE", "Bundle contains a file absent from the manifest");
            }
        }
    }

    private static List<String> verifyArtifacts(JsonNode artifacts, Inventory inventory, Path deliveryRoot) throws IOException {
        var sidecars = new LinkedHashSet<String>();
        for (var artifact : BundleContentDigest.index(artifacts, "artifactId").values()) {
            var location = artifact.path("location");
            String path = location.path("path").textValue();
            requirePath(path);
            String type = artifact.path("type").textValue();
            if (!Set.of("file", "binary", "flow", "algorithm").contains(type)) {
                throw new BundleRejectedException("BUNDLE_ARTIFACT_UNSUPPORTED", "Bundle artifact content format is unsupported");
            }
            boolean bundled = "bundle".equals(location.path("kind").textValue());
            if (bundled && Set.of(MANIFEST, SIGNATURE).contains(path)) {
                throw new BundleRejectedException("BUNDLE_ARTIFACT_MISMATCH", "Artifact points to Bundle metadata");
            }
            FileData data = bundled ? inventory.file(path) : sidecar(deliveryRoot, path);
            if (!data.digest().equals(artifact.path("sha256").textValue())
                    || !data.digest().equals(artifact.path("contentDigest").textValue())) {
                throw new BundleRejectedException("BUNDLE_ARTIFACT_MISMATCH", "Bundle artifact integrity check failed");
            }
            if (!bundled) sidecars.add(path);
        }
        return List.copyOf(sidecars);
    }

    private static BundleModels verifyDocuments(JsonNode manifest, Inventory inventory, String digest) {
        var models = BundleModels.read(inventory.file(MODELS).document());
        BundleJson.parse(inventory.file(SBOM).document());
        matchDocument(manifest, inventory, "runtimePolicy", POLICY);
        matchDocument(manifest, inventory, "diagnostics", DIAGNOSTICS);
        matchDocument(manifest, inventory, "smoke", SMOKE);
        var caseIds = new HashSet<String>();
        for (JsonNode smoke : manifest.path("smoke").path("cases")) {
            String path = smoke.path("path").textValue();
            inventory.file(path);
            if (SMOKE.equals(path) || !caseIds.add(smoke.path("id").textValue())) {
                throw new BundleRejectedException("BUNDLE_POLICY_MISMATCH", "Invalid or repeated smoke case");
            }
        }
        var source = manifest.path("source");
        var baseline = BundleJson.parse(inventory.file(BASELINE).document());
        var platform = BundleJson.parse(inventory.file(PLATFORM_REPORT).document());
        var report = BundleJson.parse(inventory.file(EXPORT_REPORT).document());
        // 历史数据集摘要来自已冻结的平台评测，已脱敏的 Bundle 文件字节由 files 单独核对。
        if (!"ACCEPTED".equals(platform.path("status").asText())
                || platform.path("reportId").asText().isBlank()
                || !manifest.path("appCode").equals(platform.path("appCode"))
                || !source.path("candidateSha256").equals(platform.path("candidateSha256"))
                || !source.path("semanticDigest").equals(platform.path("semanticDigest"))
                || !baseline.path("datasetSha256").asText().matches("[0-9a-f]{64}")
                || !baseline.path("datasetSha256").equals(platform.path("datasetSha256"))
                || !baseline.path("cases").isArray() || baseline.path("cases").isEmpty()
                || !"PASSED".equals(report.path("status").asText())
                || !manifest.path("runtime").path("profile").equals(report.path("profile"))
                || !digest.equals(report.path("contentDigest").textValue())) {
            throw new BundleRejectedException("BUNDLE_REPORT_MISMATCH", "Bundle reports do not bind the frozen candidate and content");
        }
        return models;
    }

    private static void matchDocument(JsonNode manifest, Inventory inventory, String field, String file) {
        if (!manifest.path(field).equals(BundleJson.parse(inventory.file(file).document()))) {
            throw new BundleRejectedException("BUNDLE_POLICY_MISMATCH", "Bundle declaration differs from its file: " + field);
        }
    }
}
