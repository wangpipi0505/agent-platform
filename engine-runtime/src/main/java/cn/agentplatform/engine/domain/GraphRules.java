package cn.agentplatform.engine.domain;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.graph.FlowGraphValidation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;

public final class GraphRules {
    public static final Set<String> TERMINAL =
            Set.of("SUCCEEDED", "FAILED", "SKIPPED", "ABANDONED", "CANCELLED");

    public record Preparation(String state, Long winner, List<Long> abandon) {}

    /** Original edge order and actual-SUCCEEDED ANY winner are part of the graph contract. */
    public static Preparation prepare(
            JsonNode graph, Map<String, Object> node, List<Map<String, Object>> nodes) {
        if (!"READY".equals(node.get("status"))) return new Preparation("WAIT", null, List.of());
        String id = Objects.toString(node.get("node_def_id"), "");
        var incoming = new ArrayList<Map<String, Object>>();
        var states = new ArrayList<String>();
        for (var edge : graph.path("edges"))
            if (edge.path("to").asText().equals(id)) {
                var parent =
                        nodes.stream()
                                .filter(
                                        n ->
                                                edge.path("from")
                                                        .asText()
                                                        .equals(n.get("node_def_id")))
                                .findFirst()
                                .orElseThrow(() -> new IllegalArgumentException("UNKNOWN_EDGE"));
                incoming.add(parent);
                String state = parent.get("status").toString();
                var pd = value(parent.get("definition"));
                if (TERMINAL.contains(state)
                        && pd.path("type").asText().equals("CONDITION")
                        && !value(parent.get("output")).path("selected").asText().equals(id))
                    state = "SKIPPED";
                if (edge.path("when").asText().equals("ERROR")
                        || pd.path("errorPolicy").path("onFail").asText().equals("ERROR_EDGE")
                                && pd.path("errorPolicy").path("errorEdgeTo").asText().equals(id))
                    state =
                            state.equals("FAILED")
                                    ? "SUCCEEDED"
                                    : TERMINAL.contains(state) ? "SKIPPED" : state;
                else if (state.equals("FAILED")
                        && pd.path("errorPolicy").path("onFail").asText().equals("ERROR_EDGE"))
                    state = "SKIPPED";
                states.add(state);
            }
        String mode = "ALL";
        boolean skipPass = true;
        for (var join : graph.path("joins"))
            if (join.path("nodeId").asText().equals(id)) {
                mode = join.path("semantics").asText("ALL");
                skipPass = join.path("skipCountsAs").asText("PASS").equals("PASS");
            }
        String decision = join(mode, states, skipPass);
        if (!decision.equals("READY") || !mode.equals("ANY"))
            return new Preparation(decision, null, List.of());
        var winner =
                incoming.stream()
                        .filter(n -> "SUCCEEDED".equals(n.get("status")))
                        .findFirst()
                        .orElse(null);
        if (winner == null) return new Preparation(decision, null, List.of());
        Map<String, List<String>> out = new HashMap<>();
        for (var e : graph.path("edges"))
            out.computeIfAbsent(e.path("from").asText(), k -> new ArrayList<>())
                    .add(e.path("to").asText());
        var abandon =
                incoming.stream()
                        .filter(
                                n ->
                                        !n.get("id").equals(winner.get("id"))
                                                && exclusive(
                                                        n.get("node_def_id").toString(), id, out))
                        .map(n -> ((Number) n.get("id")).longValue())
                        .toList();
        return new Preparation(decision, ((Number) winner.get("id")).longValue(), abandon);
    }

    public static String aggregate(List<Map<String, Object>> nodes, boolean runnable) {
        if (nodes.stream().allMatch(n -> TERMINAL.contains(n.get("status").toString())))
            return nodes.stream()
                            .anyMatch(
                                    n ->
                                            "FAILED".equals(n.get("status"))
                                                    && !value(n.get("definition"))
                                                            .path("errorPolicy")
                                                            .path("onFail")
                                                            .asText()
                                                            .equals("ERROR_EDGE"))
                    ? "FAILED"
                    : "SUCCEEDED";
        if (runnable) return "RUNNING";
        if (nodes.stream().anyMatch(n -> "WAITING_STEP".equals(n.get("status"))))
            return "WAITING_STEP";
        if (nodes.stream().anyMatch(n -> "WAITING_EXTERNAL".equals(n.get("status"))))
            return "WAITING_EXTERNAL";
        return "WAITING_APPROVAL";
    }

    public static Object aggregateOutput(List<Map<String, Object>> nodes) {
        return nodes.stream()
                .filter(n -> "END".equals(n.get("node_type")) && n.get("output") != null)
                .map(n -> n.get("output"))
                .findFirst()
                .orElse(nodes.getLast().get("output"));
    }

    private static JsonNode value(Object value) {
        return value == null
                ? Json.object()
                : value instanceof JsonNode n ? n : Json.read(value.toString());
    }

    public static String join(String mode, List<String> states, boolean skipPass) {
        if (states.isEmpty()) return "READY";
        if (mode.equals("ANY") && states.contains("SUCCEEDED")) return "READY";
        if (!states.stream().allMatch(TERMINAL::contains)) return "WAIT";
        if (states.stream().allMatch("FAILED"::equals)) return "FAILED";
        if (mode.equals("ANY")) return "SKIPPED";
        if (states.contains("FAILED") || states.contains("CANCELLED")) return "FAILED";
        if (states.stream().allMatch(s -> s.equals("SKIPPED") || s.equals("ABANDONED")))
            return "SKIPPED";
        return states.stream()
                        .allMatch(s -> s.equals("SUCCEEDED") || (skipPass && s.equals("SKIPPED")))
                ? "READY"
                : "SKIPPED";
    }

    // Conservatively cancel only direct exclusive predecessors; shared consumers retain execution.
    public static boolean exclusive(String branch, String join, Map<String, List<String>> out) {
        return FlowGraphValidation.exclusive(branch, join, out);
    }

    public static void validateDag(List<String> nodes, Map<String, List<String>> out) {
        FlowGraphValidation.validateDag(nodes, out);
    }
    private static boolean dependency(JsonNode value){return value!=null&&!value.isMissingNode()&&!value.isNull()&&(!value.isContainerNode()||!value.isEmpty());}
    static boolean planSkillsOnly(JsonNode snapshot) {
        var builtin = snapshot.at("/config/builtinSkillRefs");
        String type = snapshot.path("type").asText();
        if (!builtin.isMissingNode() && ("CHAT".equals(type) || "FLOW".equals(type)))
            return frozenBuiltinPlanSkills(snapshot, builtin);
        var declared = snapshot.path("config").path("skillRefs");
        var pinned = snapshot.path("dependencyVersions").path("skillRefs");
        if (!dependency(declared) && !dependency(pinned)) return true;
        if (!declared.isArray() || !pinned.isArray() || declared.size() != pinned.size()) return false;
        var codes = new HashSet<String>();
        for (int index = 0; index < declared.size(); index++) {
            var ref = declared.get(index);
            var pin = pinned.get(index);
            if (!"PLAN".equals(ref.path("usage").asText()) || !ref.path("usage").equals(pin.path("usage"))
                    || !ref.path("code").asText("").matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                    || !codes.add(ref.path("code").asText()) || !ref.path("code").equals(pin.path("code"))
                    || !ref.path("version").isIntegralNumber() || !ref.path("version").canConvertToInt()
                    || ref.path("version").asInt() < 1 || !ref.path("version").equals(pin.path("version"))
                    || ref.has("guard") && !ref.path("guard").equals(pin.path("guard"))
                    || ref.has("enabled") && !ref.path("enabled").isBoolean()
                    || !pin.path("enabled").isBoolean() || ref.path("enabled").asBoolean(true) != pin.path("enabled").asBoolean()
                    || !pin.path("skillVersionId").isIntegralNumber() || !pin.path("skillVersionId").canConvertToLong()
                    || pin.path("skillVersionId").asLong() < 1 || !pin.path("sha256").asText("").matches("[a-f0-9]{64}"))
                return false;
        }
        return true;
    }

    private static final Set<String> PLAN_REF = Set.of(
            "code", "version", "usage", "guard", "enabled", "skillVersionId", "sha256");
    private static final Set<String> PLAN_PIN = Set.of(
            "code", "version", "usage", "guard", "enabled", "skillVersionId", "sha256",
            "applicationVisible", "origins");
    private static final Set<String> BUILTIN_REF = Set.of(
            "code", "version", "skillVersionId", "sha256", "directoryRevision", "displayOrder",
            "platformEnabled", "disabledReason", "disabledBy", "disabledDraftRev");

    private static boolean frozenBuiltinPlanSkills(JsonNode snapshot, JsonNode builtinRefs) {
        var declared = bySkillCode(snapshot.at("/config/skillRefs"));
        var pins = bySkillCode(snapshot.at("/dependencyVersions/skillRefs"));
        var builtins = bySkillCode(builtinRefs);
        if (declared == null || pins == null || builtins == null || !builtinRefs.isArray()) return false;

        var directory = Json.mapper().createArrayNode();
        for (var builtin : builtins.values()) {
            if (!frozenBuiltin(builtin)) return false;
            directory.add(builtinOrigin(builtin));
        }
        if (!directory.equals(snapshot.path("builtinOrigins"))) return false;
        var codes = new LinkedHashSet<>(declared.keySet());
        codes.addAll(builtins.keySet());
        if (!codes.containsAll(pins.keySet())) return false;
        for (var code : codes) {
            var ref = declared.get(code);
            var builtin = builtins.get(code);
            var pin = pins.get(code);
            boolean activeBuiltin = builtin != null && enabledBuiltin(builtin);
            if (ref == null && !activeBuiltin) {
                if (pin != null) return false;
                continue;
            }
            if (pin == null || !fieldsOnly(pin, PLAN_PIN) || !exactPin(pin)) return false;
            if (builtin != null && !matchesPin(builtin, pin)) return false;
            if (ref != null && (!fieldsOnly(ref, PLAN_REF) || !"PLAN".equals(ref.path("usage").asText())
                    || !ref.path("usage").equals(pin.path("usage")) || !matchesPin(ref, pin)
                    || ref.has("guard") && (!ref.path("guard").isObject() || !ref.path("guard").equals(pin.path("guard")))
                    || ref.has("enabled") && !ref.path("enabled").isBoolean())) return false;
            if (ref == null && (pin.has("usage") || pin.has("guard"))) return false;
            boolean active = activeBuiltin || ref != null && ref.path("enabled").asBoolean(true);
            if (!pin.path("enabled").isBoolean() || pin.path("enabled").booleanValue() != active
                    || !pin.path("applicationVisible").isBoolean()
                    || pin.path("applicationVisible").booleanValue() != active) return false;

            var origins = Json.mapper().createArrayNode();
            if (ref != null) origins.addObject().put("kind", "APP_SELECTED").put("visibility", "APPLICATION")
                    .set("source", ref);
            if (builtin != null) origins.addObject().put("kind", "BUILTIN").put("visibility", "APPLICATION")
                    .set("source", builtinOrigin(builtin).put("enabled", activeBuiltin));
            if (!origins.equals(pin.path("origins"))) return false;
        }
        return true;
    }

    private static Map<String, JsonNode> bySkillCode(JsonNode refs) {
        var result = new LinkedHashMap<String, JsonNode>();
        if (!refs.isArray()) return refs.isMissingNode() ? result : null;
        for (var ref : refs) {
            var code = ref.path("code").textValue();
            var version = ref.path("version");
            if (code == null || !code.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                    || !version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1
                    || result.putIfAbsent(code, ref) != null) return null;
        }
        return result;
    }

    private static boolean fieldsOnly(JsonNode value, Set<String> fields) {
        return value.isObject() && value.properties().stream().allMatch(field -> fields.contains(field.getKey()));
    }

    private static boolean exactPin(JsonNode pin) {
        return positiveLong(pin.path("skillVersionId")) && pin.path("sha256").isTextual()
                && pin.path("sha256").textValue().matches("[a-f0-9]{64}");
    }

    private static boolean positiveLong(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0;
    }

    private static boolean matchesPin(JsonNode ref, JsonNode pin) {
        return ref.path("version").intValue() == pin.path("version").intValue()
                && (!ref.has("skillVersionId") || positiveLong(ref.path("skillVersionId"))
                    && ref.path("skillVersionId").longValue() == pin.path("skillVersionId").longValue())
                && (!ref.has("sha256") || ref.path("sha256").equals(pin.path("sha256")));
    }

    private static boolean frozenBuiltin(JsonNode ref) {
        var order = ref.path("displayOrder");
        if (!fieldsOnly(ref, BUILTIN_REF) || !exactPin(ref) || !positiveLong(ref.path("directoryRevision"))
                || !order.isIntegralNumber() || !order.canConvertToInt() || order.intValue() < 0
                || !ref.path("platformEnabled").isBoolean()) return false;
        if (!ref.has("disabledReason")) return !ref.has("disabledBy") && !ref.has("disabledDraftRev");
        var reason = ref.path("disabledReason").textValue();
        var actor = ref.path("disabledBy").textValue();
        return reason != null && !reason.isBlank() && reason.length() <= 512
                && actor != null && !actor.isBlank() && actor.length() <= 128
                && positiveLong(ref.path("disabledDraftRev"));
    }

    private static boolean enabledBuiltin(JsonNode ref) {
        return ref.path("platformEnabled").booleanValue() && !ref.has("disabledReason");
    }

    private static ObjectNode builtinOrigin(JsonNode ref) {
        return ((ObjectNode) ref).deepCopy().put("platformBuiltin", true)
                .put("state", enabledBuiltin(ref) ? "ACTIVE" : "DISABLED");
    }

    public static void requirePublishedFlow(JsonNode snapshot) {
        var graph = snapshot.path("definition");
        if (!"FLOW".equals(snapshot.path("type").asText())
                || !graph.isObject()
                || !graph.path("nodes").isArray()
                || graph.path("nodes").isEmpty()) throw new cn.agentplatform.common.PlatformException(403,"RUN_AUTHORITY_DENIED","运行授权或材料范围不匹配");
        if (snapshot.hasNonNull("config") && !snapshot.path("config").isObject()
                || snapshot.hasNonNull("dependencyVersions")
                        && !snapshot.path("dependencyVersions").isObject())
            throw new cn.agentplatform.common.PlatformException(403,"RUN_AUTHORITY_DENIED","运行授权或材料范围不匹配");
        for (String key :
                List.of(
                        "controlledReplay",
                        "reexecution",
                        "debugControls",
                        "controlledSkillVersion",
                        "debugSnapshot",
                        "evalCandidate",
                        "controlledDraftId"))
            if (snapshot.hasNonNull(key)) throw new cn.agentplatform.common.PlatformException(403,"RUN_AUTHORITY_DENIED","运行授权或材料范围不匹配");
        for (String key :
                List.of(
                        "promptRefs",
                        "modelEntryId",
                        "modelBinding",
                        "tools",
                        "frozenPrompts",
                        "dataSources"))
            if (dependency(snapshot.path("config").path(key))) throw new cn.agentplatform.common.PlatformException(403,"RUN_AUTHORITY_DENIED","运行授权或材料范围不匹配");
        // The owned worker has the same finite dependency gate. Reject its unsupported inputs
        // before prepareSnapshot can resolve any external reference or admission can write PENDING.
        if (!planSkillsOnly(snapshot))
            throw new cn.agentplatform.common.PlatformException(403,"RUN_AUTHORITY_DENIED","计划技能与发布快照不匹配");
        for (String key : List.of("modelRefs", "promptRefs", "ontology"))
            if (dependency(snapshot.path("dependencyVersions").path(key)))
                throw new cn.agentplatform.common.PlatformException(403,"RUN_AUTHORITY_DENIED","运行授权或材料范围不匹配");
        boolean planSkill = PlanSkill.derived(snapshot);
        for (var node : graph.path("nodes")) {
            if (!(planSkill && "SKILL".equals(node.path("type").asText()))
                    && !Set.of("START", "END", "CODE", "CONDITION").contains(node.path("type").asText()))
                throw new cn.agentplatform.common.PlatformException(403,"RUN_AUTHORITY_DENIED","运行授权或材料范围不匹配");
            for (String key :
                    List.of("skillRef", "promptRef", "modelOverride", "tools", "dataSources"))
                if (dependency(node.path(key))) throw new cn.agentplatform.common.PlatformException(403,"RUN_AUTHORITY_DENIED","运行授权或材料范围不匹配");
        }
    }


}
