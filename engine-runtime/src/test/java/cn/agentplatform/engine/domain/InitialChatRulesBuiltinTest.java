package cn.agentplatform.engine.domain;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.engine.application.ContextAssembler;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class InitialChatRulesBuiltinTest {
    private static final String DIGEST = "a".repeat(64);

    @Test
    void draftAndPublishedChatAcceptTheSameFrozenBuiltinPlanSkills() {
        var snapshot = snapshot();
        var inputs = Json.tree(Map.of("message", "Local synthetic check"));

        assertDoesNotThrow(() -> InitialChatRules.requireEvaluationSources(snapshot, inputs));
        assertDoesNotThrow(() -> InitialChatRules.requireSources(snapshot, inputs));
    }

    @Test
    void purePublishedFlowAcceptsExactBuiltinPlanReferences() {
        assertDoesNotThrow(() -> GraphRules.requirePublishedFlow(flowSnapshot()));
    }

    @Test
    void publishedFlowKeepsBuiltinIdentityAndPureGraphAdmission() {
        rejectsFlow(snapshot -> pin(snapshot, 0).put("sha256", "b".repeat(64)));
        rejectsFlow(snapshot -> ((ObjectNode) snapshot.at("/builtinOrigins/0")).put("state", "DISABLED"));
        rejectsFlow(snapshot -> {
            var declared = config(snapshot).withArray("skillRefs").addObject()
                    .put("code", "doc_docx_write").put("version", 1).put("usage", "PLAN");
            var published = pin(snapshot, 1).put("usage", "PLAN");
            published.withArray("origins").insert(0, Json.object().put("kind", "APP_SELECTED")
                    .put("visibility", "APPLICATION").set("source", declared));
            ((ObjectNode) snapshot.at("/builtinOrigins/1")).put("directoryRevision", 18);
        });
        rejectsFlow(snapshot -> config(snapshot).putObject("modelBinding").put("modelEntryId", 4));
        rejectsFlow(snapshot -> config(snapshot).putArray("tools").addObject().put("code", "doc_docx_read"));
        rejectsFlow(snapshot -> ((ObjectNode) snapshot.at("/definition/nodes/0")).put("type", "SKILL"));
        rejectsFlow(snapshot -> ((ObjectNode) snapshot.at("/definition/nodes/0")).putObject("skillRef")
                .put("code", "doc_docx_read").put("version", 1));
    }

    @Test
    void initialModelRequestLeavesPlanSkillsInTheFrozenSnapshot() {
        var snapshot = snapshot();
        var original = snapshot.deepCopy();
        var inputs = Json.tree(Map.of("message", "Model-only first turn"));
        var projected = InitialChatRules.modelConfig(snapshot);
        var request = Json.tree(new ContextAssembler().assemble(projected, inputs, List.of(), List.of()));

        assertFalse(projected.has("skillRefs"));
        assertFalse(projected.has("builtinSkillRefs"));
        assertEquals(Json.mapper().createArrayNode(), request.path("toolDefinitions"));
        assertEquals(4, request.path("modelEntryId").intValue());
        assertEquals(original, snapshot);
        pin(snapshot, 0).put("sha256", "b".repeat(64));
        assertThrows(PlatformException.class, () -> InitialChatRules.modelConfig(snapshot));
    }

    @Test
    void builtinOriginStatusDoesNotRemoveAnIndependentExplicitGrant() {
        var snapshot = snapshot();
        var origin = (ObjectNode) snapshot.at("/builtinOrigins/0");
        var local = (ObjectNode) snapshot.at("/config/builtinSkillRefs/0");
        var source = (ObjectNode) snapshot.at("/dependencyVersions/skillRefs/0/origins/1/source");
        for (var part : List.of(origin, local, source)) part.put("platformEnabled", false);
        origin.put("state", "DISABLED");
        source.put("state", "DISABLED").put("enabled", false);

        assertDoesNotThrow(() -> InitialChatRules.requireEvaluationSources(snapshot,
                Json.tree(Map.of("message", "Check source visibility"))));
    }

    @Test
    void initialChatRejectsActualToolsAndMismatchedFrozenOrigins() {
        rejects(snapshot -> config(snapshot).putArray("tools"));
        rejects(snapshot -> config(snapshot).putArray("bindingRefs"));
        rejects(snapshot -> config(snapshot).putObject("unexpected"));
        rejects(snapshot -> ((ObjectNode) snapshot.at("/config/skillRefs/0/guard")).put("changed", true));
        rejects(snapshot -> ((ObjectNode) snapshot.at("/config/builtinSkillRefs/0")).put("version", 2));
        rejects(snapshot -> ((ObjectNode) snapshot.at("/builtinOrigins/0")).put("state", "DISABLED"));
        rejects(snapshot -> pin(snapshot, 0).put("skillVersionId", 16));
        rejects(snapshot -> pin(snapshot, 0).put("sha256", "b".repeat(64)));
        rejects(snapshot -> pin(snapshot, 0).put("enabled", false));
        rejects(snapshot -> pin(snapshot, 0).put("applicationVisible", false));
        rejects(snapshot -> ((ObjectNode) pin(snapshot, 0).at("/origins/1")).put("kind", "FLOW_NODE"));
        rejects(snapshot -> ((ObjectNode) pin(snapshot, 0).at("/origins/1/source")).put("enabled", false));
        rejects(snapshot -> pin(snapshot, 1).put("usage", "PLAN"));
        rejects(snapshot -> ((com.fasterxml.jackson.databind.node.ArrayNode)
                snapshot.at("/dependencyVersions/skillRefs")).remove(1));
    }

    private static ObjectNode flowSnapshot() {
        var snapshot = snapshot().put("type", "FLOW");
        config(snapshot).remove(List.of("modelBinding", "systemPrompt", "promptSource"));
        ((ObjectNode) snapshot.path("dependencyVersions")).remove("modelRefs");
        var graph = snapshot.putObject("definition");
        graph.putArray("nodes").addObject().put("id", "start").put("type", "START");
        graph.withArray("nodes").addObject().put("id", "end").put("type", "END");
        graph.putArray("edges").addObject().put("from", "start").put("to", "end");
        return snapshot;
    }

    private static void rejectsFlow(Consumer<ObjectNode> corrupt) {
        var snapshot = flowSnapshot();
        corrupt.accept(snapshot);
        var error = assertThrows(PlatformException.class, () -> GraphRules.requirePublishedFlow(snapshot));
        assertEquals("RUN_AUTHORITY_DENIED", error.code());
    }

    private static void rejects(Consumer<ObjectNode> corrupt) {
        var snapshot = snapshot();
        corrupt.accept(snapshot);
        assertThrows(PlatformException.class, () -> InitialChatRules.requireEvaluationSources(snapshot,
                Json.tree(Map.of("message", "Reject an unverified source"))));
    }

    private static ObjectNode snapshot() {
        var declared = Json.object().put("code", "doc_docx_read").put("version", 1).put("usage", "PLAN");
        declared.putObject("guard").putArray("roles").add("OPERATOR");
        var item = builtin("doc_docx_read", 15);
        var passive = builtin("doc_docx_write", 16);
        var config = Json.object().put("systemPrompt", "Return a local synthetic acknowledgement")
                .put("promptSource", "DIRECT");
        config.putObject("modelBinding").put("modelEntryId", 4);
        config.putArray("skillRefs").add(declared);
        config.putArray("builtinSkillRefs").add(item).add(passive);

        var snapshot = Json.object().put("appCode", "builtin_docx_pilot").put("type", "CHAT")
                .put("name", "Document pilot");
        snapshot.set("config", config);
        snapshot.putObject("definition");
        snapshot.putArray("builtinOrigins").add(origin(item)).add(origin(passive));
        var deps = snapshot.putObject("dependencyVersions");
        deps.putArray("modelRefs").addObject().put("modelEntryId", 4);
        var refs = deps.putArray("skillRefs");
        var first = declared.deepCopy().put("skillVersionId", 15).put("sha256", DIGEST)
                .put("enabled", true).put("applicationVisible", true);
        var sources = first.putArray("origins");
        sources.addObject().put("kind", "APP_SELECTED").put("visibility", "APPLICATION").set("source", declared);
        sources.addObject().put("kind", "BUILTIN").put("visibility", "APPLICATION")
                .set("source", origin(item).put("enabled", true));
        refs.add(first);
        var second = Json.object().put("code", "doc_docx_write").put("version", 1)
                .put("skillVersionId", 16).put("sha256", DIGEST).put("enabled", true).put("applicationVisible", true);
        second.putArray("origins").addObject().put("kind", "BUILTIN").put("visibility", "APPLICATION")
                .set("source", origin(passive).put("enabled", true));
        refs.add(second);

        var candidate = new LinkedHashMap<String, Object>();
        for (String key : List.of("appCode", "type", "name", "description", "domain", "bizCategory", "tags",
                "config", "definition", "builtinOrigins")) candidate.put(key, snapshot.path(key));
        snapshot.put("candidateSha256", Digest.sha256(Json.canonical(candidate)));
        return snapshot;
    }

    private static ObjectNode config(ObjectNode snapshot) { return (ObjectNode) snapshot.path("config"); }

    private static ObjectNode pin(ObjectNode snapshot, int index) {
        return (ObjectNode) snapshot.at("/dependencyVersions/skillRefs").get(index);
    }

    private static ObjectNode builtin(String code, int versionId) {
        return Json.object().put("code", code).put("version", 1).put("skillVersionId", versionId)
                .put("sha256", DIGEST).put("directoryRevision", 1).put("displayOrder", versionId)
                .put("platformEnabled", true);
    }

    private static ObjectNode origin(ObjectNode builtin) {
        return builtin.deepCopy().put("platformBuiltin", true)
                .put("state", builtin.path("platformEnabled").asBoolean() ? "ACTIVE" : "DISABLED");
    }
}
