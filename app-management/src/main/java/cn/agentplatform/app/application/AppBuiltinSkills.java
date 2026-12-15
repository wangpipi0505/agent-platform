package cn.agentplatform.app.application;

import cn.agentplatform.common.BuiltinSkillSources;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Server-owned draft fields and their projection into the evaluated and published candidate. */
final class AppBuiltinSkills {
    static final String REFS = "builtinSkillRefs";
    static final String ORIGINS = "builtinOrigins";
    private static final List<String> DISABLE_FIELDS = List.of("disabledReason", "disabledBy", "disabledDraftRev");

    private AppBuiltinSkills() {}

    static void rejectClientFields(Map<String, Object> body) {
        reject(body);
        reject(body.get("config"));
        reject(body.get("definition"));
    }

    private static void reject(Object value) {
        if (value instanceof Map<?, ?> map && (map.containsKey(REFS) || map.containsKey(ORIGINS)))
            throw new PlatformException(400, "BUILTIN_SKILL_FIELDS_READ_ONLY", "内置技能及来源由服务端维护");
    }

    static Map<String, Object> editable(Map<String, Object> config) {
        if (!managed(config) && !config.containsKey(ORIGINS)) return config;
        var result = new LinkedHashMap<>(config);
        result.remove(REFS);
        result.remove(ORIGINS);
        return result;
    }

    static boolean managed(Map<String, Object> config) {
        return config.containsKey(REFS);
    }

    static List<Map<String, Object>> refs(Map<String, Object> config) {
        return AppService.objects(config.get(REFS));
    }

    static List<Map<String, Object>> directory(String appCode, Map<String, Object> response) {
        var reply = Json.tree(response);
        if (!appCode.equals(reply.path("appCode").asText()) || !reply.path("entries").isArray())
            throw malformed(null);
        var result = new ArrayList<Map<String, Object>>();
        var seen = new HashSet<String>();
        try {
            for (var entry : reply.path("entries")) {
                var version = entry.path("skillVersion");
                var id = entry.path("skillVersionId");
                var revision = entry.path("revision");
                var order = entry.path("displayOrder");
                var enabled = entry.path("enabled");
                if (!version.isIntegralNumber() || !version.canConvertToInt()
                        || !id.isIntegralNumber() || !id.canConvertToLong()
                        || !revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
                        || !order.isIntegralNumber() || !order.canConvertToInt() || order.intValue() < 0
                        || !enabled.isBoolean()) throw malformed(null);
                var pin = new BuiltinSkillSources.Pin(entry.path("skillCode").asText(), version.intValue(),
                        id.longValue(), entry.path("skillSha256").asText());
                if (!seen.add(pin.skillCode())) throw malformed(null);
                result.add(Map.of("code", pin.skillCode(), "version", pin.skillVersion(), "skillVersionId",
                        pin.skillVersionId(), "sha256", pin.skillSha256(), "directoryRevision", revision.longValue(),
                        "displayOrder", order.intValue(), "platformEnabled", enabled.booleanValue()));
            }
        } catch (PlatformException invalid) {
            if ("BUILTIN_DIRECTORY_INVALID".equals(invalid.code())) throw invalid;
            throw malformed(invalid);
        }
        return List.copyOf(result);
    }

    static Map<String, Object> refresh(Map<String, Object> prior, Map<String, Object> requested,
                                       List<Map<String, Object>> directory) {
        var previous = new LinkedHashMap<String, Map<String, Object>>();
        refs(prior).forEach(ref -> previous.put((String) ref.get("code"), ref));
        if (directory == null) {
            if (previous.isEmpty()) return requested;
            return apply(requested, refs(prior));
        }
        if (directory.isEmpty() && previous.isEmpty()) return requested;
        var refreshed = new ArrayList<Map<String, Object>>();
        for (var entry : directory) {
            var ref = new LinkedHashMap<>(entry);
            var old = previous.remove(entry.get("code"));
            if (old != null) {
                long readRevision = AppService.number(entry, "directoryRevision");
                long previousRevision = AppService.number(old, "directoryRevision");
                if (previousRevision > readRevision
                        || previousRevision == readRevision && (!pin(old).equals(pin(entry))
                            || !Objects.equals(old.get("platformEnabled"), entry.get("platformEnabled"))
                            || !Objects.equals(old.get("displayOrder"), entry.get("displayOrder"))))
                    throw malformed(null);
                for (String key : DISABLE_FIELDS)
                    if (old.containsKey(key)) ref.put(key, old.get(key));
            }
            refreshed.add(ref);
        }
        // The catalog retains disabled entries. Disappearing a previously assigned source would bypass its audit.
        if (!previous.isEmpty()) throw malformed(null);
        return apply(requested, refreshed);
    }

    private static Map<String, Object> apply(Map<String, Object> config, List<Map<String, Object>> refs) {
        var result = new LinkedHashMap<>(editable(config));
        result.put(REFS, refs);
        return result;
    }

    static Map<String, Object> change(Map<String, Object> config, String skill, String action, String reason,
                                      String actor, long revision, boolean platformEnabled) {
        var references = refs(config);
        var affected = references.stream().filter(ref -> skill.equals(ref.get("code"))).findFirst()
                .orElseThrow(() -> new PlatformException(404, "BUILTIN_SKILL_NOT_FOUND", "此应用未登记该内置技能"));
        boolean disable = "disable".equals(action);
        if (!disable && !platformEnabled)
            throw new PlatformException(409, "BUILTIN_SKILL_PLATFORM_DISABLED", "平台目录已紧急停用该技能");
        var changed = new LinkedHashMap<>(affected);
        if (disable) {
            var decision = new BuiltinSkillSources.AppDisable(reason, actor, revision);
            changed.put("disabledReason", decision.reason());
            changed.put("disabledBy", decision.updatedBy());
            changed.put("disabledDraftRev", decision.draftRevision());
        } else {
            DISABLE_FIELDS.forEach(changed::remove);
        }
        return apply(config, references.stream().map(ref -> ref == affected ? changed : ref).toList());
    }

    static boolean enabled(Map<String, Object> ref) {
        return Boolean.TRUE.equals(ref.get("platformEnabled")) && !ref.containsKey("disabledReason");
    }

    static Map<String, Object> origin(Map<String, Object> ref) {
        var result = new LinkedHashMap<>(ref);
        result.put("platformBuiltin", true);
        result.put("state", enabled(ref) ? "ACTIVE" : "DISABLED");
        return result;
    }

    static BuiltinSkillSources.Pin pin(Map<String, Object> ref) {
        return new BuiltinSkillSources.Pin(AppService.text(ref, "code"), Math.toIntExact(AppService.number(ref, "version")),
                AppService.number(ref, "skillVersionId"), AppService.text(ref, "sha256"));
    }

    static void checkVersions(Map<String, Object> config, Map<String, Object> definition) {
        if (!managed(config)) return;
        var byCode = new LinkedHashMap<String, Long>();
        var declarations = new ArrayList<>(refs(config));
        declarations.addAll(AppService.objects(config.get("skillRefs")));
        for (var node : AppService.objects(definition.get("nodes")))
            if (node.get("skillRef") instanceof Map<?, ?>)
                declarations.add(AppService.object(node.get("skillRef")));
        for (var source : AppService.objects(config.get("capabilityPackages")))
            for (var binding : AppService.objects(source.get("bindings")))
                declarations.add(Map.of("code", AppService.text(binding, "skillCode"),
                        "version", AppService.number(binding, "version")));
        for (var declaration : declarations) {
            String code = AppService.text(declaration, "code");
            long version = AppService.number(declaration, "version");
            var prior = byCode.putIfAbsent(code, version);
            if (prior != null && !Objects.equals(prior, version))
                throw conflict(code);
        }
    }

    static PlatformException conflict(String code) {
        return new PlatformException(409, "SKILL_VERSION_CONFLICT", "同一技能的来源绑定了不同版本或摘要：" + code);
    }

    private static PlatformException malformed(Throwable cause) {
        var error = new PlatformException(502, "BUILTIN_DIRECTORY_INVALID", "内置技能目录响应无法核实");
        if (cause != null) error.initCause(cause);
        return error;
    }
}
