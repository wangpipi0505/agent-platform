package cn.agentplatform.app.domain;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import java.util.*;

/** 声明与已发布契约的比较规则；注册资格只由技能服务实际注册表决定。 */
public record CapabilityBinding(String route, Object environmentDeclaration,
        Map<String, Object> identity, Map<String, Object> executionInterface,
        List<Map<String, Object>> tools, Map<String, Map<String, Object>> supplied,
        PlatformDocumentRoute documentRoute) {

    public static Map<String, Object> plan(Map<String, Object> body) {
        if (!Set.of("environment", "routeProfileId", "bindings").containsAll(body.keySet()))
            throw bad("解析计划仅接受 environment/routeProfileId/bindings");
        var result = new LinkedHashMap<String, Object>();
        result.put("environment", CapabilityValues.text(body, "environment"));
        result.put("routeProfileId", CapabilityValues.text(body, "routeProfileId"));
        result.put("bindings", CapabilityValues.objects(body.get("bindings")));
        return result;
    }

    public static CapabilityBinding select(Map<String, Object> pkg, Map<String, Object> plan) {
        var environments = CapabilityValues.object(CapabilityValues.object(pkg.get("software")).get("environments"));
        String environment = plan.get("environment").toString(), routeId = plan.get("routeProfileId").toString();
        if (!environments.containsKey(environment)) throw bad("environment 未在本包声明");
        var profiles = CapabilityValues.objects(pkg.get("routeProfiles"));
        var interfaces = CapabilityValues.objects(pkg.get("interfaces"));
        Map<String, Object> profile = profiles.isEmpty()
                ? Map.of("id", routeId, "execution", routeId)
                : profiles.stream().filter(p -> routeId.equals(p.get("id"))).findFirst()
                        .orElseThrow(() -> bad("routeProfileId 未在本包声明"));
        var endpoint = interfaces.stream().filter(p -> profile.get("execution").equals(p.get("id"))).findFirst()
                .orElseThrow(() -> bad("路线执行入口未声明"));
        var ontology = CapabilityValues.object(pkg.getOrDefault("ontology", Map.of()));
        Object ontologyRef = profile.getOrDefault("ontology", ontology.isEmpty() || "NONE".equals(ontology.get("mode"))
                ? "none" : ontology.get("space") + "@" + ontology.get("release"));
        if (!"none".equals(ontologyRef)) throw unresolved("本体绑定须在应用阶段完成精确发布核验");
        var identity = CapabilityValues.object(pkg.get("identity"));
        if (!CapabilityValues.objects(identity.get("secrets")).isEmpty() || endpoint.containsKey("authRef"))
            throw new PlatformException(409, "UNRESOLVED_SECRET_BINDING", "声明中的密钥引用尚无受控绑定");
        if (identity.get("scopes") instanceof Collection<?> scopes && !scopes.isEmpty())
            throw unresolved("声明 scopes 尚无受控映射");
        List<Map<String, Object>> selected = new ArrayList<>();
        var all = CapabilityValues.objects(pkg.get("tools"));
        if (profile.containsKey("tools")) {
            for (Object toolId : (List<?>) profile.get("tools"))
                selected.add(all.stream().filter(t -> toolId.equals(t.get("id"))).findFirst()
                        .orElseThrow(() -> bad("路线工具未声明")));
        } else {
            for (var tool : all)
                if (!Boolean.FALSE.equals(tool.get("enabled")) && endpoint.get("id").equals(tool.get("binding"))) selected.add(tool);
        }
        if (selected.isEmpty()) throw bad("路线没有启用工具");
        var document = PlatformDocumentRoute.isReserved(pkg)
                ? PlatformDocumentRoute.select(pkg, environment, environments.get(environment), profile, interfaces, selected)
                : null;
        var ids = new HashSet<String>();
        for (var tool : selected) {
            ids.add(tool.get("id").toString());
            if (Boolean.FALSE.equals(tool.get("enabled"))
                    || document == null && !endpoint.get("id").equals(tool.get("binding")))
                throw new PlatformException(409, "CAPABILITY_ROUTE_BINDING_CONFLICT", "选中路线工具必须启用并使用同一执行入口");
        }
        var supplied = new LinkedHashMap<String, Map<String, Object>>();
        for (var binding : CapabilityValues.objects(plan.get("bindings"))) {
            if (!binding.keySet().equals(Set.of("toolId", "skillRef"))) throw bad("binding 仅接受 toolId/skillRef");
            String id = CapabilityValues.text(binding, "toolId");
            if (!ids.contains(id) || supplied.putIfAbsent(id, referenceShape(binding.get("skillRef"))) != null)
                throw bad("额外或重复的工具 binding");
        }
        return new CapabilityBinding(routeId, environments.get(environment), identity, endpoint, List.copyOf(selected), supplied, document);
    }

    private static Map<String, Object> referenceShape(Object raw) {
        var ref = CapabilityValues.object(raw);
        if (!ref.keySet().containsAll(Set.of("code", "version"))
                || !Set.of("code", "version", "sha256").containsAll(ref.keySet())) throw bad("skillRef 需要精确 code/version");
        if (ref.containsKey("sha256") && (!(ref.get("sha256") instanceof String sha) || !sha.matches("[0-9a-f]{64}")))
            throw bad("skillRef.sha256 必须是小写 SHA-256");
        return ref;
    }

    public Map<String, Object> reference(Map<String, Object> tool) {
        var explicit = supplied.get(tool.get("id"));
        var declared = tool.containsKey("skillRef") ? referenceShape(tool.get("skillRef")) : null;
        if (explicit == null && declared == null)
            throw new PlatformException(409, "CAPABILITY_BINDING_REQUIRED", "工具缺少精确已发布技能引用");
        if (explicit == null) return declared;
        if (declared == null) return explicit;
        for (String key : List.of("code", "version", "sha256"))
            if (declared.containsKey(key) && explicit.containsKey(key)
                    && !Json.tree(declared.get(key)).equals(Json.tree(explicit.get(key)))) throw conflict("skillRef." + key);
        var merged = new LinkedHashMap<>(declared); merged.putAll(explicit); return merged;
    }

    public Map<String, Object> mapping(Map<String, Object> tool, Map<String, Object> ref, Map<String, Object> actual) {
        if (ref.containsKey("sha256") && !ref.get("sha256").equals(actual.get("sha256")))
            throw new PlatformException(409, "CAPABILITY_BINDING_DIGEST_MISMATCH", "声明技能摘要与精确发布版本不同");
        var definition = CapabilityValues.object(actual.get("definition"));
        var selectedInterface = documentRoute == null ? executionInterface : documentRoute.executionInterface(tool);
        var documentConnection = documentRoute == null ? null : documentRoute.binding(tool, ref, actual, identity.get("guard"));
        String kind = selectedInterface.get("kind").toString();
        String type = switch (kind) { case "HTTP_SYNC", "HTTP_ASYNC" -> "HTTP"; default -> kind; };
        equal(type, definition.get("type"), "interface.kind");
        if (Set.of("HTTP_SYNC", "MCP", "PROCESS").contains(kind)) equal("SYNC", definition.get("invocationKind"), "invocationKind");
        if (kind.equals("HTTP_ASYNC") && !Set.of("SUBMIT_QUERY", "CALLBACK").contains(definition.get("invocationKind"))) throw conflict("invocationKind");
        if (kind.startsWith("HTTP")) {
            equal(selectedInterface.get("endpoint"), definition.get("endpoint"), "endpoint");
            declared(selectedInterface, "httpMethod", definition, "httpMethod");
            declared(selectedInterface, "timeoutMs", definition, "timeoutMs");
            if (kind.equals("HTTP_ASYNC")) {
                var reconciliation = CapabilityValues.object(executionInterface.get("reconciliation"));
                var actualPolicy = CapabilityValues.object(definition.getOrDefault("reconciliation", Map.of()));
                reconciliation.forEach((key, value) -> equal(value, actualPolicy.get(key), "reconciliation." + key));
            }
        } else if (kind.equals("MCP")) {
            equal(executionInterface.get("serverRef"), definition.get("endpoint"), "serverRef");
            // MCP执行器读取顶层超时；显式声明必须一致，省略时不替旧包增加条件。
            declared(executionInterface, "timeoutMs", definition, "timeoutMs");
            if (tool.containsKey("operation")) equal(tool.get("operation"), definition.get("toolName"), "operation");
        } else if (kind.equals("PROCESS")) {
            var process = CapabilityValues.object(definition.get("process"));
            equal(executionInterface.get("command"), process.get("command"), "command");
            equal(executionInterface.get("protocol"), actual.get("resolvedProcessProtocol"), "protocol");
            declared(executionInterface, "workDir", process, "workDirRoot");
            declared(executionInterface, "timeoutMs", process, "timeoutMs");
        } else if (kind.equals("ALGORITHM")) equal(executionInterface.get("jobTemplate"), definition.get("jobTemplate"), "jobTemplate");
        if (documentRoute == null && tool.containsKey("operation") && !kind.equals("MCP")) {
            var source = CapabilityValues.object(definition.getOrDefault("importSource", Map.of()));
            equal(tool.get("operation"), source.get("toolCode"), "operation");
        }
        var execution = CapabilityValues.object(definition.get("execution"));
        for (String field : List.of("readonly", "sideEffect", "idempotent")) declared(tool, field, execution, field);
        if ("READ_ONLY".equals(tool.get("exposure"))) {
            equal(true, execution.get("readonly"), "readonly"); equal(false, execution.get("sideEffect"), "sideEffect");
            equal("READ_ONLY", definition.get("riskLevel"), "riskLevel");
        } else {
            equal(false, execution.get("readonly"), "readonly"); equal("CONFIRM_REQUIRED", definition.get("riskLevel"), "riskLevel");
            equal(new TreeSet<>((List<String>) tool.get("confirmRoles")),
                    new TreeSet<>((List<String>) execution.getOrDefault("confirmRoles", List.of())), "confirmRoles");
        }
        var approval = CapabilityValues.object(execution.getOrDefault("approval", Map.of()));
        equal(tool.getOrDefault("riskLevel", "STANDARD"), approval.getOrDefault("risk", "STANDARD"), "approval.risk");
        for (String field : List.of("inputSchema", "outputSchema", "errorSemantics"))
            if (tool.get(field) instanceof Map<?, ?> object && !object.isEmpty()) equal(object, definition.get(field), field);
        // 数组规则的先后次序也是声明的一部分；历史空声明仍不增加绑定条件。
        if (tool.get("errorSemantics") instanceof Collection<?> rules && !rules.isEmpty())
            equal(rules, definition.get("errorSemantics"), "errorSemantics");
        if (tool.containsKey("pagination")) {
            var pagination = CapabilityValues.object(definition.getOrDefault("pagination", Map.of()));
            String mode = tool.get("pagination").toString().toUpperCase(Locale.ROOT);
            // 注册期允许非空分页配置省略 mode，其有效含义为 PAGE；未配置分页才是 NONE。
            equal(mode, pagination.getOrDefault("mode", pagination.isEmpty() ? "NONE" : "PAGE"), "pagination");
        }
        if (tool.get("artifacts") instanceof Collection<?> artifacts && !artifacts.isEmpty()) throw unresolved("产物声明尚无精确运行绑定");
        declared(identity, "outboundIdentity", definition, "identity");
        if (identity.get("guard") instanceof Map<?, ?> guard && !guard.isEmpty()) equal(guard, definition.get("guard"), "identity.guard");
        var result = new LinkedHashMap<String, Object>();
        result.put("routeProfileId", route); result.put("toolId", tool.get("id"));
        result.put("interfaceId", selectedInterface.get("id")); result.put("skillCode", actual.get("code"));
        result.put("skillVersionId", actual.get("skillVersionId")); result.put("version", actual.get("version"));
        result.put("sha256", actual.get("sha256"));
        if (documentConnection != null) result.putAll(documentConnection);
        return result;
    }

    public void requireCompleteMapping(List<Map<String, Object>> bindings) {
        if (documentRoute != null)
            PlatformDocumentRoute.requireSameConnection(bindings.stream().map(binding -> binding.get("documentConnection")).toList());
    }

    private static void declared(Map<String, Object> from, String key, Map<String, Object> to, String target) {
        if (from.containsKey(key)) equal(from.get(key), to.get(target), key);
    }
    private static void equal(Object declared, Object actual, String field) {
        if (!Json.tree(declared).equals(Json.tree(actual))) throw conflict(field);
    }
    private static PlatformException conflict(String field) {
        return new PlatformException(409, "CAPABILITY_BINDING_CONFLICT", "声明与发布技能不一致: " + field);
    }
    private static PlatformException unresolved(String message) { return new PlatformException(409, "CAPABILITY_BINDING_REQUIRED", message); }
    private static PlatformException bad(String message) { return new PlatformException(400, "INVALID_INPUT", message); }
}
