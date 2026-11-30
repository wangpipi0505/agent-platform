package cn.agentplatform.engine.domain;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;

/** The execution graph is engine-owned. The confirmed target selects one published dependency. */
public final class PlanSkill {
    private PlanSkill() {}

    public static JsonNode pin(JsonNode snapshot, String target) {
        JsonNode selected = null;
        for (JsonNode pin : snapshot.path("dependencyVersions").path("skillRefs")) {
            String key = "skill:" + pin.path("code").asText() + "@" + pin.path("version").asText()
                    + "#" + pin.path("sha256").asText();
            if (!key.equals(target)) continue;
            if (selected != null || !"PLAN".equals(pin.path("usage").asText()) || !pin.path("enabled").asBoolean()
                    || !pin.path("skillVersionId").isIntegralNumber() || pin.path("skillVersionId").asLong() < 1
                    || !pin.path("sha256").asText().matches("[0-9a-f]{64}")) throw mismatch();
            selected = pin;
        }
        if (selected == null) throw mismatch();
        return selected;
    }

    public static JsonNode project(JsonNode published, String target) {
        var pin = pin(published, target);
        var source = (ObjectNode) published.deepCopy();
        var declared = Json.mapper().createArrayNode();
        for (var ref : published.path("config").path("skillRefs"))
            if (ref.path("code").equals(pin.path("code")) && ref.path("version").equals(pin.path("version"))
                    && "PLAN".equals(ref.path("usage").asText()) && ref.path("enabled").asBoolean(true)
                    && (!ref.has("guard") || ref.path("guard").equals(pin.path("guard")))) declared.add(ref);
        if (declared.size() != 1) throw mismatch();
        // Keep app access guards, data labels, budgets and connection bindings on the isolated run.
        var config = Json.object();
        for (String key : List.of("guard", "requiredLabels", "dataClassification", "budgets", "bindingRefs"))
            if (published.path("config").has(key)) config.set(key, published.path("config").get(key));
        config.set("skillRefs", declared);
        source.set("config", config);
        source.set("dependencyVersions", Json.tree(Map.of("skillRefs", List.of(pin), "modelRefs", List.of())));
        source.put("type", "FLOW");
        source.put("planSkillTarget", target);
        source.set("definition", definition());
        return source;
    }

    public static boolean derived(JsonNode snapshot) {
        if (!snapshot.has("planSkillTarget")) return false;
        pin(snapshot, snapshot.path("planSkillTarget").asText());
        if (!definition().equals(snapshot.path("definition"))) throw mismatch();
        return true;
    }

    private static JsonNode definition() {
        return Json.tree(Map.of("nodes", List.of(Map.of("id","invoke","type","SKILL"),
                Map.of("id","end","type","END","args","${invoke.output}")),
                "edges", List.of(Map.of("from","invoke","to","end"))));
    }

    private static PlatformException mismatch() {
        return new PlatformException(409, "PLAN_SKILL_MISMATCH", "计划技能与已发布的启用版本或摘要不符");
    }
}
