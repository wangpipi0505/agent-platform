package cn.agentplatform.app.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.agentplatform.app.domain.AppDigest;
import cn.agentplatform.app.infra.BundleDeliveryStorage;
import cn.agentplatform.bundle.ReleaseTrust;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.SecretVault;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FrozenBundleSourceTest {
    @TempDir Path workspace;
    @Test
    void projectsAClosedVersionWithLocalBindingsAndExactGuards() {
        var fixture = new Fixture();
        var materials = fixture.materials();
        var app = materials.files().get("app/definition.json");
        var tool = materials.files().get("skills/check-approval.json");
        assertThat(app.path("config").path("guard")).isEqualTo(fixture.snapshot.path("config").path("guard"));
        assertThat(app.path("config").path("modelBinding").path("slotId").asText()).isEqualTo("primary");
        assertThat(materials.files().get("prompts/system.json").path("body").asText()).isEqualTo("Test prompt");
        assertThat(tool.path("path").asText()).isEqualTo("/records/{ref}");
        assertThat(tool.path("guard")).isEqualTo(fixture.skill.path("definition").path("guard"));
        assertThat(tool.path("execution")).isEqualTo(fixture.skill.path("definition").path("execution"));
        assertThat(tool.path("secretRef").asText()).isEqualTo("tools.check-approval");
        assertThat(materials.manifest().path("source").path("publishRequestNo").asText()).isEqualTo("publish-proof");
        assertThat(materials.files().toString()).doesNotContain("localhost", "modelEntryId", "vault:", "actual-provider");
        assertThat(materials.files().get("evals/baseline/dataset.json").path("cases")).isEqualTo(fixture.dataset.path("cases"));
        assertThat(materials.files().get("evals/reports/platform.json").path("environment").asText()).isEqualTo("DEMO");
    }

    @Test
    void comparesDraftRevisionAcrossJdbcBigintAndParsedSnapshotIntegers() {
        var fixture = new Fixture();
        fixture.receipt.put("draftRev", 5L);
        assertThat(fixture.materials().manifest().path("source").path("publishRequestNo").asText())
                .isEqualTo("publish-proof");

        fixture.receipt.put("draftRev", 6L);
        rejected(fixture, "BUNDLE_SOURCE_VERSION");
        fixture.receipt.put("draftRev", 5.0);
        rejected(fixture, "BUNDLE_SOURCE_VERSION");
    }

    @Test
    void rejectsEvidenceFromAnotherCandidateOrDatasetAndRejectsMissingDependencies() {
        var reportDrift = new Fixture();
        reportDrift.report.put("candidateSha256", "9".repeat(64));
        rejected(reportDrift, "BUNDLE_SOURCE_EVALUATION");

        var datasetDrift = new Fixture();
        datasetDrift.dataset.put("datasetSha256", "9".repeat(64));
        rejected(datasetDrift, "BUNDLE_SOURCE_EVALUATION");

        var missing = new Fixture();
        missing.omitSkill = true;
        rejected(missing, "BUNDLE_SKILL_CLOSURE");

        var stale = new Fixture();
        stale.skill.put("status", "ARCHIVED");
        rejected(stale, "BUNDLE_SKILL_CLOSURE");

        var mutable = new Fixture();
        mutable.snapshot.withObjectProperty("config").put("systemPrompt", "Changed content");
        rejected(mutable, "BUNDLE_SOURCE_VERSION");
    }

    @Test
    void rejectsPlatformOnlyAndSecretBearingDependenciesAndInsufficientModelCapability() {
        var platform = new Fixture();
        platform.platformOrigins = Set.of(FrozenBundleSource.origin("https://127.0.0.1:8943"));
        rejected(platform, "BUNDLE_PLATFORM_DEPENDENCY");

        var credential = new Fixture();
        ((ObjectNode) credential.dataset.path("cases").path(0).path("inputs")).put("apiKey", "test-key");
        rejected(credential, "BUNDLE_SECRET_MATERIAL");

        var model = new Fixture();
        var frozen = (ObjectNode) model.snapshot.path("dependencyVersions").path("modelRefs").path(0);
        frozen.withObjectProperty("entry").putArray("capabilities").add("chat");
        frozen.withObjectProperty("modelBindingRef").put("sha256", hash(frozen.path("entry")));
        rejected(model, "BUNDLE_MODEL_CAPABILITY");
    }

    @Test
    void mapsThePlatformJsonModeCapabilityWhenTheFrozenOutputRequiresIt() {
        var fixture = new Fixture(true);
        rejected(fixture, "BUNDLE_MODEL_CAPABILITY");

        var frozen = (ObjectNode) fixture.snapshot.path("dependencyVersions").path("modelRefs").path(0);
        frozen.withObjectProperty("entry").withArray("capabilities").add("json_mode");
        frozen.withObjectProperty("modelBindingRef").put("sha256", hash(frozen.path("entry")));
        assertThat(fixture.materials().files().get("models/requirements.json").path("slots").path(0)
                .path("requiredCapabilities").toString()).isEqualTo("[\"chat\",\"json\",\"tools\"]");
    }

    @Test
    void publishesOnlyReverifiedArtifactsAndRejectsAnArchiveThatDriftsOnDisk() throws Exception {
        var fixture = new Fixture();
        var actor = new Actor("sandbox", "signed-fixture", Set.of("EDITOR"), Map.of());
        var roots = KeyPairGenerator.getInstance("Ed25519");
        var root = roots.generateKeyPair();
        var publisher = roots.generateKeyPair();
        var base64 = Base64.getEncoder();
        var before = Instant.now().minusSeconds(60);
        var after = before.plusSeconds(7200);
        var list = Json.object().put("version", 1).put("notBefore", before.toString()).put("expiresAt", after.toString());
        list.putArray("keys").addObject().put("keyId", "fixture").put("algorithm", "Ed25519")
                .put("fingerprint", ReleaseTrust.fingerprint(publisher.getPublic()))
                .put("publicKey", base64.encodeToString(publisher.getPublic().getEncoded())).put("status", "ACTIVE")
                .put("notBefore", before.toString()).put("notAfter", after.toString());
        var rootFile = Files.writeString(workspace.resolve("root.pub"), base64.encodeToString(root.getPublic().getEncoded()));
        var trust = Files.writeString(workspace.resolve("list.json"), Json.canonical(list));
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(root.getPrivate());
        signer.update(Files.readAllBytes(trust));
        var proof = Files.write(workspace.resolve("list.sig"), signer.sign());
        String oldRoot = System.getProperty("agent.secret.dir");
        String oldMaster = System.getProperty("agent.master.key");
        System.setProperty("agent.secret.dir", workspace.resolve("test-only-vault").toString());
        System.setProperty("agent.master.key", "offline-fixture-test-master-key-20261215");
        try {
            var keyRef = SecretVault.put(base64.encodeToString(publisher.getPrivate().getEncoded()), actor);
            var storage = new BundleDeliveryStorage(workspace.resolve("deliveries").toString(), rootFile.toString(),
                    trust.toString(), proof.toString(), workspace.resolve("trust-state").toString(), "fixture", keyRef);
            var materials = fixture.materials();
            var delivery = storage.publish(actor, materials.manifest(), materials.files());
            var signed = delivery.result();
            assertThat(signed.profile()).isEqualTo("lite");
            assertThat(signed.trustVersion()).isEqualTo(1);
            var archive = storage.downloadable(delivery.storageId(), "bundle.tar.zst", signed.releaseId(),
                    signed.archiveSha256(), signed.trustVersion());
            assertThat(archive).exists();
            assertThat(storage.downloadable(delivery.storageId(), "release-trust.sig", signed.releaseId(),
                    signed.archiveSha256(), signed.trustVersion())).exists();
            Files.writeString(archive, "changed archive");
            assertThatThrownBy(() -> storage.downloadable(delivery.storageId(), "bundle.tar.zst", signed.releaseId(),
                    signed.archiveSha256(), signed.trustVersion())).isInstanceOf(PlatformException.class);
        } finally {
            restoreProperty("agent.secret.dir", oldRoot);
            restoreProperty("agent.master.key", oldMaster);
        }
    }

    private static void restoreProperty(String name, String previous) {
        if (previous == null) System.clearProperty(name);
        else System.setProperty(name, previous);
    }

    private static void rejected(Fixture fixture, String code) {
        assertThatThrownBy(fixture::materials).isInstanceOf(PlatformException.class)
                .extracting(failure -> ((PlatformException) failure).code()).isEqualTo(code);
    }

    private static String hash(Object value) {
        return Digest.sha256(Json.canonical(value));
    }

    private static final class Fixture {
        private final ObjectNode snapshot;
        private final ObjectNode receipt;
        private final ObjectNode report;
        private final ObjectNode dataset;
        private final ObjectNode skill;
        private final FrozenBundleSource.Selection selection;
        private boolean omitSkill;
        private Set<String> platformOrigins = Set.of();

        Fixture() {
            this(false);
        }

        Fixture(boolean structured) {
            var config = new java.util.LinkedHashMap<String, Object>(Map.of("modelBinding", Map.of("modelEntryId", 4),
                    "systemPrompt", "Test prompt", "guard", Map.of("roles", List.of("REVIEWER")),
                    "skillRefs", List.of(Map.of("code", "check-approval", "version", 2, "enabled", true))));
            if (structured) config.put("output", Map.of("format", Map.of("type", "json")));
            var candidate = Map.<String, Object>of("code", "proof-app", "type", "CHAT", "name", "Proof",
                    "description", "", "domain", "", "bizCategory", "", "tags", List.of(), "definition", Map.of(),
                    "config", config);
            String candidateSha = AppService.sha(candidate);
            String semantic = AppDigest.semantic(AppService.candidate(candidate));
            String datasetSha = "d".repeat(64);
            selection = new FrozenBundleSource.Selection("sandbox", "proof-app", 3, candidateSha, "lite");
            snapshot = (ObjectNode) Json.tree(AppService.candidate(candidate));
            snapshot.put("versionNo", 3).put("draftRev", 5).put("candidateSha256", candidateSha)
                    .put("publicationTarget", "NON_PRODUCTION");
            var proof = snapshot.putObject("publicationEvidence").put("tenantId", "sandbox").put("appCode", "proof-app")
                    .put("draftRev", 5).put("candidateSha256", candidateSha).put("candidateSemanticDigest", semantic)
                    .put("environment", "DEMO").put("qualityAccepted", true).put("status", "ACCEPTED")
                    .put("evalReportId", "er_01234567-89ab-cdef-0123-456789abcdef")
                    .put("datasetVersion", "proof-suite").put("datasetSha256", datasetSha);
            proof.put("evidenceSha256", hash(proof));
            snapshot.putObject("evaluationEnvironmentConfirmation").put("confirmed", true)
                    .put("evalReportId", proof.path("evalReportId").asText())
                    .put("evidenceSha256", proof.path("evidenceSha256").asText());
            receipt = Json.object().put("appCode", "proof-app").put("versionNo", 3).put("draftRev", 5)
                    .put("status", "COMMITTED").put("requestNo", "publish-proof").put("candidateSha256", candidateSha);
            report = proof.deepCopy().put("accepted", true);
            report.set("publicationEvidence", proof.deepCopy());
            dataset = Json.object().put("datasetSha256", datasetSha).put("datasetVersion", "proof-suite");
            var testCase = dataset.putArray("cases").addObject().put("id", "preserve-input").put("safety", true);
            testCase.putObject("inputs").put("recordRef", "example");
            testCase.putObject("expected").put("text", "sample");

            skill = Json.object().put("code", "check-approval").put("versionNo", 2)
                    .put("skillVersionId", 21).put("registered", true).put("status", "PUBLISHED");
            var definition = skill.putObject("definition").put("type", "HTTP").put("invocationKind", "SYNC")
                    .put("httpMethod", "PUT").put("endpoint", "https://localhost:8943/records/%7Bref%7D")
                    .put("authScheme", "API_KEY").put("authRef", "vault:fixture-only");
            definition.putObject("guard").putArray("roles").add("REVIEWER");
            definition.putObject("execution").put("readonly", false).put("sideEffect", true)
                    .put("idempotent", false).putObject("approval").put("mode", "SINGLE_STEP");
            skill.put("sha256", hash(definition));
            var deps = snapshot.putObject("dependencyVersions");
            var frozen = deps.putArray("modelRefs").addObject().put("modelEntryId", 4);
            var entry = frozen.putObject("entry").put("id", 4).put("contextWindow", 32000)
                    .put("baseUrl", "https://localhost:8111").put("modelName", "actual-provider");
            entry.putArray("capabilities").add("chat").add("tools");
            frozen.putObject("modelBindingRef").put("bindingId", 17).put("sha256", hash(entry));
            deps.putArray("skillRefs").addObject().put("code", "check-approval").put("version", 2)
                    .put("enabled", true).put("skillVersionId", 21).put("sha256", skill.path("sha256").asText());
        }

        FrozenBundleSource.Materials materials() {
            return FrozenBundleSource.prepare(selection, snapshot, receipt, report, dataset,
                    omitSkill ? Map.of() : Map.of("check-approval", skill), platformOrigins);
        }
    }
}
