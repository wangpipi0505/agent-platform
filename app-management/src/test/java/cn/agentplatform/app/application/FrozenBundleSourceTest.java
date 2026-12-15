package cn.agentplatform.app.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.agentplatform.app.domain.AppDigest;
import cn.agentplatform.app.infra.AppAuthorityTransport;
import cn.agentplatform.app.infra.BundleDeliveryStorage;
import cn.agentplatform.bundle.BundleVerifier;
import cn.agentplatform.bundle.PortableDocumentTool;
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
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

class FrozenBundleSourceTest {
    @TempDir Path workspace;
    @Test
    void projectsAClosedVersionWithLocalBindingsAndExactGuards() {
        var fixture = new Fixture();
        var materials = fixture.materials();
        var app = materials.files().get("app/definition.json");
        var tool = materials.files().get("skills/check-approval.json");
        assertThat(app.path("config").path("guard")).isEqualTo(fixture.snapshot.path("config").path("guard"));
        assertThat(app.path("config").path("skillRefs")).isEqualTo(fixture.snapshot.path("config").path("skillRefs"));
        assertThat(materials.manifest().path("runtime").path("requiredCapabilities").toString())
                .isEqualTo("[\"chat\",\"model.byo\",\"tool.http\",\"confirm.local\"]");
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
    void projectsTheExactBuiltinDocxContractWithoutPortalBindingOrOriginMetadata() {
        var definition = docxRead();
        var fixture = new Fixture("doc_docx_read", definition, true);
        var materials = fixture.materials();
        var tool = materials.files().get("skills/doc_docx_read.json");
        assertThat(tool.path("authScheme").asText()).isEqualTo(PortableDocumentTool.AUTH);
        assertThat(tool.path("path").asText()).isEqualTo("/v1/docx/read");
        assertThat(tool.path("documentSource").path("sha256").asText()).isEqualTo(hash(definition));
        assertThat(tool.path("documentSource").path("skillVersionId").asInt()).isEqualTo(21);
        assertThat(tool.has("returnSpec") || tool.has("reconciliation")).isFalse();
        assertThat(materials.manifest().path("runtime").path("requiredCapabilities").toString())
                .contains("tool.document.docx");
        var config = materials.files().get("app/definition.json").path("config");
        assertThat(config.path("skillRefs").path(0).path("code").asText()).isEqualTo("doc_docx_read");
        assertThat(materials.files().toString()).doesNotContain("8843", "bindingRefs", "builtinSkillRefs", "directoryRevision");
        fixture.platformOrigins = Set.of("http://127.0.0.1:8843");
        rejected(fixture, "BUNDLE_PLATFORM_DEPENDENCY");
        var nonEmptyReceipt = definition.deepCopy();
        nonEmptyReceipt.withObjectProperty("reconciliation").put("endpoint", "http://127.0.0.1:8843/receipt");
        rejected(new Fixture("doc_docx_read", nonEmptyReceipt, true), "BUNDLE_SKILL_UNSUPPORTED");
        definition.remove("bindingRefs");
        rejected(new Fixture("doc_docx_read", definition, true), "BUNDLE_SKILL_UNSUPPORTED");
    }

    private static ObjectNode docxRead() {
        return (ObjectNode) Json.read("""
                {"type":"HTTP","invocationKind":"SYNC","httpMethod":"POST","riskLevel":"READ_ONLY",
                 "endpoint":"http://127.0.0.1:8843/v1/docx/read","authScheme":"NONE","timeoutMs":30000,
                 "bindingRefs":[{"profileId":"doc-toolkit","profileRev":1,"bindingId":"doc-toolkit",
                                 "bindingRev":1,"operation":"docx.read","environment":"LOCAL"}],
                 "guard":{},"execution":{"readonly":true,"sideEffect":false,"idempotent":true},
                 "inputSchema":{"type":"object","required":["params","artifactId"],
                                "properties":{"params":{"type":"string"},"artifactId":{"type":"string"}}},
                 "outputSchema":{"type":"object"},"returnSpec":{},"reconciliation":{},
                 "httpMapping":{"multipart":{"fields":[{"name":"params","from":"params"}],
                    "files":[{"name":"file","from":"artifactId","filename":"input.docx","required":true,
                              "maxBytes":16777216,"allowedContentTypes":["%s"]}]}}}
                """.formatted(PortableDocumentTool.MIME));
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

    @ParameterizedTest
    @ValueSource(strings = {"CONFIRM", "ONTOLOGY", "LOOP"})
    void refusesUnsupportedFrozenFlowNodesBeforeSigning(String type) {
        var graph = flowGraph();
        ((ObjectNode) graph.path("nodes").path(2)).put("type", type);
        rejected(new Fixture(graph), "FLOW_NODE_UNSUPPORTED");
    }

    @Test
    void refusesCyclesAndUnpackagedFlowResourcesBeforeSigning() {
        var cyclic = flowGraph();
        cyclic.withArray("edges").addObject().put("from", "assistant").put("to", "lookup");
        rejected(new Fixture(cyclic), "FLOW_DAG_REQUIRED");

        var prompt = flowGraph();
        ((ObjectNode) prompt.path("nodes").path(2)).putObject("promptRef").put("code", "extra").put("version", 2);
        rejected(new Fixture(prompt), "FLOW_PROMPT_UNSUPPORTED");

        var model = flowGraph();
        ((ObjectNode) model.path("nodes").path(2)).putObject("modelOverride").put("modelEntryId", 4);
        rejected(new Fixture(model), "FLOW_MODEL_SLOT_UNSUPPORTED");

        var retrieval = flowGraph();
        var node = (ObjectNode) retrieval.path("nodes").path(2);
        node.put("type", "RETRIEVE").putArray("dataSources").add("platform-index");
        node.putObject("args").put("query", "test");
        rejected(new Fixture(retrieval), "FLOW_RETRIEVAL_UNSUPPORTED");
    }

    @Test
    void refusesUnpinnedOrDisabledFlowTools() {
        var wrong = flowGraph();
        ((ObjectNode) wrong.path("nodes").path(1).path("skillRef")).put("version", 3);
        rejected(new Fixture(wrong), "BUNDLE_SKILL_CLOSURE");

        var disabled = flowGraph();
        ((ObjectNode) disabled.path("nodes").path(1).path("skillRef")).put("enabled", false);
        var frozen = new Fixture(disabled);
        ((ObjectNode) frozen.snapshot.path("dependencyVersions").path("skillRefs").path(0)).put("enabled", false);
        rejected(frozen, "BUNDLE_SKILL_CLOSURE");
    }

    @Test
    void signsFrozenFlowIncludingGraphOnlySkillAndVerifiesTheRuntimeMaterials() throws Exception {
        var graph = flowWithRepeatedSkill();
        var fixture = new Fixture(graph);
        fixture.useChatOnlyModel();
        var materials = fixture.materials();
        var app = materials.files().get("app/definition.json");
        assertThat(app.path("definition")).isEqualTo(graph);
        assertThat(app.path("config").path("skillRefs")).hasSize(1);
        assertThat(app.path("config").path("skillRefs").path(0).path("code").asText()).isEqualTo("check-approval");
        assertThat(app.path("config").path("skillRefs").path(0).path("explicitNodeOnly").booleanValue()).isTrue();
        var capabilities = materials.manifest().path("runtime").path("requiredCapabilities").toString();
        assertThat(capabilities).contains("task", "flow.execute", "flow.subagents", "tool.http", "confirm.local");
        assertThat(materials.files().get("models/requirements.json").path("slots").path(0)
                .path("requiredCapabilities").toString()).isEqualTo("[\"chat\"]");
        assertThat(materials.files().get("prompts/system.json").path("source").asText()).isEqualTo("TEMPLATE");
        assertThat(materials.files().get("evals/baseline/dataset.json").path("cases")).isEqualTo(fixture.dataset.path("cases"));
        var verified = signAndRead(materials, false);
        assertThat(verified.app().type()).isEqualTo("FLOW");
        assertThat(verified.app().systemPrompt()).isEqualTo("Frozen flow prompt");
        assertThat(verified.frozenDefinition().path("definition")).isEqualTo(graph);
        assertThat(verified.skillIdentities()).containsOnlyKeys("check-approval");
        assertThat(verified.skillIdentities().get("check-approval").version()).isEqualTo(2);
    }

    @Test
    void retainsApplicationToolVisibilityWhenApplicationAndGraphPinsAreIdentical() {
        var fixture = new Fixture(false, flowGraph(), true);
        var flow = fixture.materials();
        var declaration = flow.files().get("app/definition.json").path("config").path("skillRefs");
        assertThat(declaration).hasSize(1);
        assertThat(declaration.path(0).has("explicitNodeOnly")).isFalse();
        fixture.useChatOnlyModel();
        rejected(fixture, "BUNDLE_MODEL_CAPABILITY");
    }

    @Test
    void requiresTheSessionReadCapabilityForPortableRetrieval() {
        var graph = flowGraph();
        var node = (ObjectNode) graph.path("nodes").path(2);
        node.put("type", "RETRIEVE").putObject("args").put("query", "${input.recordRef}");
        var fixture = new Fixture(graph);
        fixture.useChatOnlyModel();
        var capabilities = fixture.materials().manifest().path("runtime").path("requiredCapabilities").toString();
        assertThat(capabilities).contains("flow.execute", "memory.local-read").doesNotContain("flow.subagents");
    }

    @Test
    void officialExporterResolvesAnExactRepeatedPinOnceAndRejectsConflictsBeforeResolvingSkills() {
        var fixture = new Fixture(flowWithRepeatedSkill());
        var apps = mock(AppService.class);
        var db = mock(JdbcTemplate.class);
        var transport = mock(AppAuthorityTransport.class);
        var storage = mock(BundleDeliveryStorage.class);
        var service = new BundleExportService(db, apps, transport, storage, "http://127.0.0.1:18080", "http://127.0.0.1:18081",
                "http://127.0.0.1:18082", "http://127.0.0.1:18083", "http://127.0.0.1:18084", "http://127.0.0.1:18085",
                "", "NON_PRODUCTION");
        String appCode = fixture.selection.appCode();
        String candidate = fixture.selection.candidateSha256();
        when(apps.version(appCode, 3)).thenReturn(AppService.object(Json.mapper().convertValue(fixture.snapshot, Map.class)));
        when(db.queryForList(anyString(), eq("sandbox"), eq(appCode), eq(3), eq(candidate)))
                .thenReturn(List.of(AppService.object(Json.mapper().convertValue(fixture.receipt, Map.class))));
        String prefix = "/internal/agent-bundles/" + appCode + "/versions/3";
        when(transport.call(eq("http://127.0.0.1:18085"), startsWith(prefix + "/evaluation?"), isNull(), anyLong()))
                .thenReturn(Map.of("report", fixture.report, "dataset", fixture.dataset));
        String toolPath = prefix + "/skills/check-approval/2?candidateSha256=" + candidate
                + "&skillSha256=" + fixture.skill.path("sha256").textValue();
        when(transport.call(eq("http://127.0.0.1:18083"), eq(toolPath), isNull(), anyLong()))
                .thenReturn(AppService.object(Json.mapper().convertValue(fixture.skill, Map.class)));
        var actor = new Actor("sandbox", "export-fixture", Set.of("EDITOR"), Map.of());
        var result = new BundleVerifier.Result("release", "content", "archive", "lite", 1);
        when(storage.publish(eq(actor), any(), any())).thenReturn(new BundleDeliveryStorage.Delivery(UUID.randomUUID(), result, "root"));

        assertThat(service.create(actor, appCode, 3, candidate, "lite").releaseId()).isEqualTo(result.releaseId());
        verify(transport).call(eq("http://127.0.0.1:18083"), eq(toolPath), isNull(), anyLong());

        var conflicting = (ObjectNode) fixture.snapshot.path("dependencyVersions").path("skillRefs").path(1);
        conflicting.put("sha256", "f".repeat(64));
        when(apps.version(appCode, 3)).thenReturn(AppService.object(Json.mapper().convertValue(fixture.snapshot, Map.class)));
        assertThatThrownBy(() -> service.create(actor, appCode, 3, candidate, "lite")).isInstanceOf(PlatformException.class)
                .extracting(failure -> ((PlatformException) failure).code()).isEqualTo("BUNDLE_SKILL_CLOSURE");
        verify(transport).call(eq("http://127.0.0.1:18083"), eq(toolPath), isNull(), anyLong());
        verify(transport, never()).call(eq("http://127.0.0.1:18083"), eq(toolPath.replace(
                fixture.skill.path("sha256").textValue(), "f".repeat(64))), isNull(), anyLong());
        verify(storage).publish(eq(actor), any(), any());
    }

    @Test
    void publishesOnlyReverifiedArtifactsAndRejectsAnArchiveThatDriftsOnDisk() throws Exception {
        signAndRead(new Fixture().materials(), true);
    }

    private BundleVerifier.VerifiedDelivery signAndRead(FrozenBundleSource.Materials materials, boolean tamper)
            throws Exception {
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
            var delivery = storage.publish(actor, materials.manifest(), materials.files());
            var signed = delivery.result();
            assertThat(signed.profile()).isEqualTo("lite");
            assertThat(signed.trustVersion()).isEqualTo(1);
            var archive = storage.downloadable(delivery.storageId(), "bundle.tar.zst", signed.releaseId(),
                    signed.archiveSha256(), signed.trustVersion());
            assertThat(archive).exists();
            assertThat(storage.downloadable(delivery.storageId(), "release-trust.sig", signed.releaseId(),
                    signed.archiveSha256(), signed.trustVersion())).exists();
            var releaseTrust = ReleaseTrust.read(Files.readAllBytes(trust), Files.readAllBytes(proof), root.getPublic());
            var verified = BundleVerifier.verifyForRuntime(archive, archive.getParent(), releaseTrust, Instant.now(),
                    "lite", "1.0.0", signed.archiveSha256());
            assertThat(verified.result()).isEqualTo(signed);
            if (tamper) {
                Files.writeString(archive, "changed archive");
                assertThatThrownBy(() -> storage.downloadable(delivery.storageId(), "bundle.tar.zst", signed.releaseId(),
                        signed.archiveSha256(), signed.trustVersion())).isInstanceOf(PlatformException.class);
            }
            return verified;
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

    private static ObjectNode flowGraph() {
        var graph = Json.object().put("definitionVersion", "1.0").put("entry", "start").put("trigger", "TASK");
        var input = graph.putArray("inputs").addObject().put("name", "recordRef").put("type", "STRING");
        input.put("required", true);
        var nodes = graph.putArray("nodes");
        nodes.addObject().put("id", "start").put("type", "START");
        var lookup = nodes.addObject().put("id", "lookup").put("type", "SKILL");
        lookup.putObject("skillRef").put("code", "check-approval").put("version", 2);
        lookup.putObject("args").put("ref", "${input.recordRef}");
        nodes.addObject().put("id", "assistant").put("type", "AGENT").putObject("args").put("request", "${input.recordRef}");
        nodes.addObject().put("id", "end").put("type", "END");
        var edges = graph.putArray("edges");
        edges.addObject().put("from", "start").put("to", "lookup");
        edges.addObject().put("from", "lookup").put("to", "assistant");
        edges.addObject().put("from", "assistant").put("to", "end");
        graph.putArray("joins");
        graph.putObject("executionRules").put("parallel", false).put("maxParallel", 1).put("cyclesForbidden", true);
        return graph;
    }

    private static ObjectNode flowWithRepeatedSkill() {
        var graph = flowGraph();
        ObjectNode extra = graph.path("nodes").path(1).deepCopy();
        graph.withArray("nodes").add(extra.put("id", "lookup-again"));
        ((ObjectNode) graph.path("edges").path(1)).put("to", "lookup-again");
        graph.withArray("edges").addObject().put("from", "lookup-again").put("to", "assistant");
        return graph;
    }

    private static final class Fixture {
        private final ObjectNode snapshot;
        private final ObjectNode receipt;
        private final ObjectNode report;
        private final ObjectNode dataset;
        private final ObjectNode skill;
        private final FrozenBundleSource.Selection selection;
        private final String skillCode;
        private boolean omitSkill;
        private Set<String> platformOrigins = Set.of();

        Fixture() {
            this(false);
        }

        Fixture(boolean structured) {
            this(structured, null, true);
        }

        Fixture(ObjectNode graph) {
            this(false, graph, false);
        }

        Fixture(String skillCode, ObjectNode definition, boolean builtin) {
            this(false, null, true, skillCode, definition, builtin);
        }

        private Fixture(boolean structured, ObjectNode graph, boolean applicationTool) {
            this(structured, graph, applicationTool, "check-approval", null, false);
        }

        private Fixture(boolean structured, ObjectNode graph, boolean applicationTool, String skillCode,
                        ObjectNode overrideDefinition, boolean builtin) {
            this.skillCode = skillCode;
            var config = new java.util.LinkedHashMap<String, Object>(Map.of("modelBinding", Map.of("modelEntryId", 4),
                    "systemPrompt", "Test prompt", "guard", Map.of("roles", List.of("REVIEWER")),
                    "skillRefs", List.of(Map.of("code", skillCode, "version", 2, "enabled", true))));
            if (builtin) {
                config.remove("skillRefs");
                config.put("builtinSkillRefs", List.of(Map.of("code", skillCode, "version", 2,
                        "skillVersionId", 21, "sha256", hash(overrideDefinition), "directoryRevision", 1, "platformEnabled", true)));
                if (overrideDefinition.has("bindingRefs")) {
                    config.put("bindingRefs", Json.mapper().convertValue(overrideDefinition.path("bindingRefs"), List.class));
                }
            }
            if (structured) config.put("output", Map.of("format", Map.of("type", "json")));
            var template = Json.object().put("content", "Frozen flow prompt");
            template.putArray("variables");
            template.putObject("outputContract");
            if (graph != null) {
                if (!applicationTool) config.remove("skillRefs");
                config.remove("systemPrompt");
                config.put("promptSource", "TEMPLATE");
                config.put("promptRefs", List.of(Map.of("code", "flow-prompt", "version", 1, "sha256", hash(template))));
            }
            var candidate = Map.<String, Object>of("code", "proof-app", "type", graph == null ? "CHAT" : "FLOW",
                    "name", "Proof", "description", "", "domain", "", "bizCategory", "", "tags", List.of(),
                    "definition", graph == null ? Map.of() : Json.mapper().convertValue(graph, Map.class),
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

            skill = Json.object().put("code", skillCode).put("versionNo", 2)
                    .put("skillVersionId", 21).put("registered", true).put("status", "PUBLISHED");
            var definition = skill.putObject("definition").put("type", "HTTP").put("invocationKind", "SYNC")
                    .put("httpMethod", "PUT").put("endpoint", "https://localhost:8943/records/%7Bref%7D")
                    .put("authScheme", "API_KEY").put("authRef", "vault:fixture-only");
            definition.putObject("guard").putArray("roles").add("REVIEWER");
            definition.putObject("execution").put("readonly", false).put("sideEffect", true)
                    .put("idempotent", false).putObject("approval").put("mode", "SINGLE_STEP");
            if (overrideDefinition != null) {
                definition = overrideDefinition.deepCopy();
                skill.set("definition", definition);
            }
            skill.put("sha256", hash(definition));
            var deps = snapshot.putObject("dependencyVersions");
            var frozen = deps.putArray("modelRefs").addObject().put("modelEntryId", 4);
            var entry = frozen.putObject("entry").put("id", 4).put("contextWindow", 32000)
                    .put("baseUrl", "https://localhost:8111").put("modelName", "actual-provider");
            entry.putArray("capabilities").add("chat").add("tools");
            frozen.putObject("modelBindingRef").put("bindingId", 17).put("sha256", hash(entry));
            var pins = deps.putArray("skillRefs");
            var pin = Json.object().put("code", skillCode).put("version", 2).put("enabled", true)
                    .put("skillVersionId", 21).put("sha256", skill.path("sha256").asText());
            if (builtin) {
                pin.put("applicationVisible", true).putArray("origins").addObject()
                        .put("kind", "BUILTIN").put("visibility", "APPLICATION").putObject("source").put("directoryRevision", 1);
            }
            if (applicationTool) pins.add(pin.deepCopy());
            if (graph != null) {
                for (var node : graph.path("nodes")) {
                    if (node.path("skillRef").isObject()) pins.add(pin.deepCopy());
                }
                String sha = hash(template);
                deps.putArray("frozenPrompts")
                        .add(template.put("status", "PUBLISHED").put("code", "flow-prompt").put("version", 1).put("sha256", sha));
            }
        }

        FrozenBundleSource.Materials materials() {
            return FrozenBundleSource.prepare(selection, snapshot, receipt, report, dataset,
                    omitSkill ? Map.of() : Map.of(skillCode, skill), platformOrigins);
        }

        void useChatOnlyModel() {
            var frozen = (ObjectNode) snapshot.path("dependencyVersions").path("modelRefs").path(0);
            frozen.withObjectProperty("entry").putArray("capabilities").add("chat");
            frozen.withObjectProperty("modelBindingRef").put("sha256", hash(frozen.path("entry")));
        }
    }
}
