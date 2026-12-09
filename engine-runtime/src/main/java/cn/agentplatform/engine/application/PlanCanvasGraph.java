package cn.agentplatform.engine.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.engine.domain.GraphRules;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Translates the fixed source revision without dropping execution constraints. */
final class PlanCanvasGraph {
    private static final Pattern SKILL =
            Pattern.compile("skill:([A-Za-z][A-Za-z0-9_-]{0,63})@([1-9][0-9]{0,8})#([a-f0-9]{64})");
    private static final Pattern MODEL = Pattern.compile("model:([1-9][0-9]{0,17})");

    private PlanCanvasGraph() {}

    static Map<String, Object> convert(JsonNode source, String validationStatus) {
        var issues = new ArrayList<Map<String, Object>>();
        var nodes = new ArrayList<Map<String, Object>>();
        var edges = new ArrayList<Map<String, String>>();
        var mappings = new ArrayList<Map<String, String>>();
        var joins = new ArrayList<Map<String, String>>();
        var ids = new LinkedHashMap<String, String>();
        var outgoing = new LinkedHashMap<String, List<String>>();
        if (!"VALID".equals(validationStatus) || !source.path("steps").isArray() || source.path("steps").isEmpty())
            issues.add(issue("", "steps", "INVALID_GRAPH", "请选择已通过校验且含步骤的计划修订"));
        for (var step : source.path("steps")) {
            String id = step.path("stepId").asText();
            if (!id.matches("[A-Za-z0-9_-]{1,62}") || ids.putIfAbsent(id, "n_" + id) != null) {
                issues.add(issue(id, "stepId", "INVALID_GRAPH", "步骤编码非法或重复"));
            }
        }
        outgoing.put("start", new ArrayList<>());
        ids.values().forEach(id -> outgoing.put(id, new ArrayList<>()));
        outgoing.put("end", new ArrayList<>());
        nodes.add(Map.of("id", "start", "type", "START"));
        for (var step : source.path("steps")) {
            String stepId = step.path("stepId").asText();
            String id = ids.get(stepId);
            if (id == null) continue;
            var node = new LinkedHashMap<String, Object>();
            node.put("id", id);
            node.put("name", step.path("name").asText(stepId));
            switch (step.path("kind").asText()) {
                case "SKILL" -> skill(step, stepId, node, issues);
                case "MODEL" -> model(step, stepId, node, issues);
                case "CONDITION" -> condition(step, stepId, ids, node, issues);
                default -> issues.add(issue(stepId, "kind", "UNSUPPORTED_STEP_KIND", "当前流程节点无法表达此步骤类型"));
            }
            if (step.path("required").isBoolean() && !step.path("required").booleanValue())
                issues.add(issue(stepId, "required", "SEMANTICS_NOT_PRESERVED", "步骤可选执行语义无法确定"));
            if (step.path("inputBindings").isObject() && !step.path("inputBindings").isEmpty())
                node.put("args", step.path("inputBindings"));
            if (step.hasNonNull("condition") && !"CONDITION".equals(step.path("kind").asText()))
                issues.add(issue(stepId, "condition", "SEMANTICS_NOT_PRESERVED", "此节点的条件执行没有对应流程边"));
            if (step.hasNonNull("outputSchemaRef") && !step.path("outputContract").isObject())
                issues.add(issue(stepId, "outputSchemaRef", "REFERENCE_UNRESOLVED", "未取得固定版本的输出 Schema"));
            if (step.path("outputContract").isObject()) node.put("outputContract", step.path("outputContract"));
            copyErrorPolicy(step, stepId, ids, node, issues);
            var dependencies = step.path("dependsOn");
            if (dependencies.isEmpty()) outgoing.get("start").add(id);
            else {
                for (var dependency : dependencies) {
                    String parent = ids.get(dependency.asText());
                    if (parent == null)
                        issues.add(issue(stepId, "dependsOn", "INVALID_DEPENDENCY", "依赖的步骤不存在"));
                    else outgoing.get(parent).add(id);
                }
                if (dependencies.size() > 1) joins.add(Map.of("nodeId", id, "semantics", "ALL", "skipCountsAs", "PASS"));
            }
            if (node.containsKey("type")) {
                nodes.add(node);
                mappings.add(Map.of("stepId", stepId, "nodeId", id, "type", node.get("type").toString()));
            }
        }
        nodes.add(Map.of("id", "end", "type", "END"));
        ids.values().forEach(id -> {
            if (outgoing.get(id).isEmpty()) outgoing.get(id).add("end");
        });
        outgoing.forEach((from, targets) -> targets.forEach(to -> edges.add(Map.of("from", from, "to", to))));
        for (var node : nodes) {
            if (!"CONDITION".equals(node.get("type"))) continue;
            var branches = Json.tree(node.get("branches"));
            var branchTargets = new java.util.HashSet<String>();
            branches.forEach(branch -> branchTargets.add(branch.path("to").asText(branch.path("else").asText())));
            if (!branchTargets.equals(Set.copyOf(outgoing.get(node.get("id")))))
                issues.add(issue(node.get("id").toString().substring(2), "branches", "INVALID_DEPENDENCY",
                        "条件分支目标与步骤依赖不一致"));
        }
        try {
            GraphRules.validateDag(new ArrayList<>(outgoing.keySet()), outgoing);
        } catch (PlatformException invalid) {
            issues.add(issue("", "dependsOn", "INVALID_GRAPH", "流程包含环路或错误依赖"));
        }
        var rules = source.path("executionRules").isObject() ? source.path("executionRules")
                : Json.tree(Map.of("parallel", false, "maxParallel", 1, "cyclesForbidden", true));
        var graph = Map.of("definitionVersion", "1.0", "trigger", "TASK", "entry", "start",
                "inputs", source.path("inputs").isArray() ? source.path("inputs") : List.of(),
                "outputs", source.path("outputs").isArray() ? source.path("outputs") : List.of(),
                "nodes", nodes, "edges", edges, "joins", joins, "executionRules", rules);
        return Map.of("validation", Map.of("ok", issues.isEmpty(), "issues", issues),
                "definition", graph, "nodeMapping", Map.of("nodes", mappings, "edges", edges));
    }

    private static void skill(JsonNode step, String id, Map<String, Object> node, List<Map<String, Object>> issues) {
        var ref = SKILL.matcher(step.path("targetRef").asText());
        if (!ref.matches()) {
            issues.add(issue(id, "targetRef", "REFERENCE_UNRESOLVED", "技能引用需指定版本和摘要"));
            return;
        }
        node.put("type", "SKILL");
        node.put("skillRef", Map.of("code", ref.group(1), "version", Integer.parseInt(ref.group(2)), "sha256", ref.group(3)));
    }

    private static void model(JsonNode step, String id, Map<String, Object> node, List<Map<String, Object>> issues) {
        var ref = MODEL.matcher(step.path("targetRef").asText());
        var prompt = step.path("promptRef");
        if (!ref.matches() || !prompt.isObject() || prompt.path("templateCode").asText().isBlank()
                || !prompt.path("version").isIntegralNumber() || prompt.path("version").asInt() < 1) {
            issues.add(issue(id, "targetRef", "REFERENCE_UNRESOLVED", "模型节点需固定模型条目和提示模板版本"));
            return;
        }
        node.put("type", "LLM");
        node.put("modelOverride", Map.of("modelEntryId", Long.parseLong(ref.group(1))));
        node.put("promptRef", prompt);
    }

    private static void condition(JsonNode step, String id, Map<String, String> ids,
            Map<String, Object> node, List<Map<String, Object>> issues) {
        var branches = new ArrayList<Map<String, String>>();
        for (var branch : step.path("branches")) {
            if (branch.hasNonNull("else") && ids.containsKey(branch.path("else").asText()))
                branches.add(Map.of("else", ids.get(branch.path("else").asText())));
            else if (!branch.path("when").asText().isBlank() && ids.containsKey(branch.path("to").asText()))
                branches.add(Map.of("when", branch.path("when").asText(), "to", ids.get(branch.path("to").asText())));
            else issues.add(issue(id, "branches", "SEMANTICS_NOT_PRESERVED", "分支需要明确谓词和固定目标"));
        }
        long fallbacks = branches.stream().filter(branch -> branch.containsKey("else")).count();
        if (branches.size() < 2 || fallbacks != 1 || !branches.getLast().containsKey("else"))
            issues.add(issue(id, "branches", "SEMANTICS_NOT_PRESERVED", "条件至少需要一个谓词及最后的默认分支"));
        node.put("type", "CONDITION");
        node.put("branches", branches);
    }

    private static void copyErrorPolicy(JsonNode step, String id, Map<String, String> ids,
            Map<String, Object> node, List<Map<String, Object>> issues) {
        var policy = step.path("failurePolicy");
        if (policy.isEmpty()) return;
        Set<String> supported = Set.of("onFail", "retries", "timeoutMs", "errorEdgeTo", "defaultValue");
        var keys = new java.util.HashSet<String>();
        policy.fieldNames().forEachRemaining(keys::add);
        var mode = policy.path("onFail").asText("TERMINATE");
        if (!policy.isObject() || !supported.containsAll(keys)
                || !Set.of("TERMINATE", "ERROR_EDGE", "DEFAULT_VALUE").contains(mode)) {
            issues.add(issue(id, "failurePolicy", "SEMANTICS_NOT_PRESERVED", "失败策略没有等价的流程策略"));
            return;
        }
        var canonical = ((com.fasterxml.jackson.databind.node.ObjectNode) policy).deepCopy();
        if ("ERROR_EDGE".equals(mode)) {
            var target = ids.get(policy.path("errorEdgeTo").asText());
            if (target == null) {
                issues.add(issue(id, "failurePolicy", "INVALID_DEPENDENCY", "错误分支目标不存在"));
                return;
            }
            canonical.put("errorEdgeTo", target);
        }
        node.put("errorPolicy", canonical);
    }

    private static Map<String, Object> issue(String step, String field, String code, String message) {
        return Map.of("stepId", step, "field", field, "code", code, "severity", "BLOCK", "message", message);
    }
}
