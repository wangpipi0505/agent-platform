package cn.agentplatform.engine.application;

import cn.agentplatform.common.BuiltinSkillSources;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.HttpCurrentAuthorityClient.RetainedAuthorization;
import cn.agentplatform.engine.infra.RuntimeClients;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/** Checks mutable catalog decisions without replacing the immutable release's tool definitions. */
final class RuntimeReleaseSkills {
    private RuntimeReleaseSkills() {}

    static void requireAdmission(RuntimeClients clients, RetainedAuthorization proof, String appCode, JsonNode snapshot) {
        var pins = snapshot.path("resolvedPlugins");
        requirePlugins(clients, proof, appCode, pins);
        var builtin = new ArrayList<BuiltinSkillSources.Effective>();
        for (var tool : snapshot.at("/dependencyVersions/skillRefs")) {
            if (!tool.path("enabled").asBoolean(true)) continue;
            var origins = new ArrayList<BuiltinSkillSources.Origin>();
            for (var origin : tool.path("origins")) {
                if ("BUILTIN".equals(origin.path("kind").asText())) {
                    if (!(origin.path("source") instanceof ObjectNode provenance)) throw directoryMissing();
                    origins.add(new BuiltinSkillSources.Origin(BuiltinSkillSources.Kind.BUILTIN,
                            BuiltinSkillSources.Visibility.valueOf(origin.path("visibility").asText()), provenance, null));
                }
            }
            if (!origins.isEmpty()) builtin.add(new BuiltinSkillSources.Effective(new BuiltinSkillSources.Pin(
                    tool.path("code").textValue(), tool.path("version").intValue(),
                    tool.path("skillVersionId").longValue(), tool.path("sha256").textValue()), origins, true,
                    tool.path("applicationVisible").asBoolean(true)));
        }
        if (builtin.isEmpty()) return;
        var directory = clients.builtinDirectory(proof, appCode);
        if (!appCode.equals(directory.path("appCode").textValue()) || !directory.path("entries").isArray()) throw directoryMissing();
        var current = new HashMap<String, Boolean>();
        var disabled = new HashSet<String>();
        for (var entry : directory.path("entries")) {
            var code = entry.path("skillCode").textValue();
            if (code == null || !entry.path("enabled").isBoolean() || current.putIfAbsent(code, entry.path("enabled").booleanValue()) != null)
                throw directoryMissing();
            if (!entry.path("enabled").booleanValue()) disabled.add(code);
        }
        if (builtin.stream().anyMatch(skill -> !current.containsKey(skill.pin().skillCode()))) throw directoryMissing();
        var blocked = BuiltinSkillSources.emergencyBlocked(builtin, disabled);
        if (!blocked.isEmpty()) throw new PlatformException(409, "BUILTIN_SKILL_PLATFORM_DISABLED",
                "平台已紧急停用技能 " + String.join("、", blocked));
    }

    static void requireTool(RuntimeClients clients, RetainedAuthorization proof, String appCode, JsonNode snapshot,
                            String skillCode, long skillVersionId) {
        var pins = snapshot.path("resolvedPlugins");
        if (pins.isMissingNode()) return;
        if (!pins.isArray()) throw malformed();
        var selected = Json.mapper().createArrayNode();
        for (var pin : pins) {
            if (!pin.path("capabilities").isArray()) throw malformed();
            var capabilities = Json.mapper().createArrayNode();
            for (var capability : pin.path("capabilities")) {
                if (skillCode.equals(capability.path("skillCode").asText())) {
                    if (skillVersionId != capability.path("skillVersionId").asLong()) throw malformed();
                    capabilities.add(capability);
                }
            }
            if (!capabilities.isEmpty()) {
                var selectedPin = (ObjectNode) pin.deepCopy();
                selectedPin.set("capabilities", capabilities);
                selected.add(selectedPin);
            }
        }
        requirePlugins(clients, proof, appCode, selected);
    }

    static void requirePlugins(RuntimeClients clients, RetainedAuthorization proof, String appCode, JsonNode pins) {
        if (pins.isMissingNode()) return;
        if (!pins.isArray()) throw malformed();
        if (pins.isEmpty()) return;
        var request = Json.object();
        request.put("appCode", appCode);
        var bindings = request.putArray("plugins");
        for (var pin : pins) {
            var item = bindings.addObject();
            for (var field : List.of("pluginCode", "version", "pluginVersionId", "manifestDigest")) {
                if (!pin.hasNonNull(field)) throw malformed();
                item.set(field, pin.get(field));
            }
            if (!pin.path("capabilities").isArray() || pin.path("capabilities").isEmpty()) throw malformed();
            var capabilities = item.putArray("capabilities");
            for (var cap : pin.path("capabilities")) {
                var part = capabilities.addObject();
                for (var field : List.of("type", "ref", "digest")) {
                    if (!cap.hasNonNull(field)) throw malformed();
                    part.set(field, cap.get(field));
                }
            }
        }
        JsonNode answer;
        try {
            answer = clients.resolveReleasePlugins(proof, request);
        } catch (PlatformException error) {
            if (error.status() == 403) throw new PlatformException(403, "PLUGIN_TOOL_NOT_AUTHORIZED", "插件已停用或当前授权范围不包含此能力");
            throw error;
        }
        if (!appCode.equals(answer.path("appCode").textValue()) || !pins.equals(answer.path("plugins"))) throw malformed();
    }

    private static PlatformException directoryMissing() {
        return new PlatformException(409, "BUILTIN_SKILL_DIRECTORY_UNAVAILABLE", "试点内置技能的紧急状态无法核对");
    }

    private static PlatformException malformed() {
        return new PlatformException(409, "PLUGIN_BINDING_MISMATCH", "插件核验结果与原发布冻结版本不一致");
    }
}
