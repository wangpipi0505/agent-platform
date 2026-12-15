package cn.agentplatform.app.application;

import cn.agentplatform.common.DocumentToolkitOperations;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Plan references are allocated only when a registered source resolved the approved document route. */
final class CapabilityPlanReferences {
    private static final String PACKAGE = "platform-docs";
    private static final String CONNECTION = "doc-toolkit";

    private CapabilityPlanReferences() {}

    static void markDocumentPlan(Map<String, Object> source) {
        if (!PACKAGE.equals(source.get("packageId")) || !CONNECTION.equals(source.get("routeProfileId"))) return;
        var bindings = AppService.objects(source.get("bindings"));
        if (bindings.size() != DocumentToolkitOperations.ALL.size()
                || bindings.stream().anyMatch(binding -> !isDocumentOperation(PACKAGE, binding))
                || bindings.stream().map(binding -> binding.get("skillCode")).distinct().count() != bindings.size())
            throw conflict("文档计划必须来自已解析的六项固定操作");
        source.put("skillUsage", "PLAN");
    }

    static boolean isDocumentOperation(Object packageId, Map<String, Object> binding) {
        if (!PACKAGE.equals(packageId)) return false;
        var operation = DocumentToolkitOperations.forSkill(binding.get("skillCode"));
        return operation != null && operation.connectionOperation().equals(binding.get("documentOperation"))
                && binding.get("documentConnection") instanceof Map<?, ?> connection
                && CONNECTION.equals(connection.get("profileId")) && CONNECTION.equals(connection.get("bindingId"));
    }

    static boolean planOnly(Map<String, Object> source) {
        return "PLAN".equals(source.get("skillUsage"));
    }

    static Map<String, Map<String, Object>> from(List<Map<String, Object>> sources) {
        var refs = new LinkedHashMap<String, Map<String, Object>>();
        for (var source : sources) {
            boolean planOnly = planOnly(source);
            for (var binding : AppService.objects(source.get("bindings"))) {
                String code = AppService.text(binding, "skillCode");
                Object version = binding.get("version");
                var ref = planOnly ? Map.<String, Object>of("code", code, "version", version, "usage", "PLAN")
                        : Map.<String, Object>of("code", code, "version", version);
                var previous = refs.putIfAbsent(code, ref);
                if (previous != null && !Json.canonical(previous).equals(Json.canonical(ref)))
                    throw conflict("相同技能存在不同来源版本");
            }
        }
        return refs;
    }

    static void requireNodeReference(Map<String, Map<String, Object>> refs, Object supplied) {
        var ref = AppService.object(supplied);
        var expected = refs.get(AppService.text(ref, "code"));
        if (expected == null || "PLAN".equals(expected.get("usage")) || !Json.canonical(expected).equals(Json.canonical(ref)))
            throw conflict("流程内嵌技能必须使用已绑定的精确版本且允许节点调用");
    }

    private static PlatformException conflict(String message) {
        return new PlatformException(409, "CAPABILITY_SOURCE_CONFLICT", message);
    }
}
