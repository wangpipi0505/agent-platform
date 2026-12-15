package cn.agentplatform.app.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The publication report is the only source of resolved plugin metadata in an App snapshot. */
final class PublicationPluginPins {
    static final String CHECK = "manifest 插件引用";
    static final String SNAPSHOT = "resolvedPlugins";
    static final String PATH = "/internal/plugins/resolve";

    private PublicationPluginPins() {}

    static List<Map<String, Object>> managed(Object declarations) {
        return AppService.objects(declarations).stream().filter(plugin -> "platform-docs".equals(plugin.get("pluginCode"))
                || plugin.get("capabilities") instanceof List<?> capabilities && capabilities.stream().anyMatch(raw ->
                raw instanceof String ref && ref.startsWith("SKILL:") && ref.contains("@"))).toList();
    }

    static List<Map<String, Object>> resolve(String code, Object declarations, List<Map<String, Object>> skillRefs,
                                              AppPublicationService.Port port) {
        var refs = skillRefs.stream().map(ref -> ref.get("code") + "@" + ref.get("version"))
                .collect(java.util.stream.Collectors.toSet());
        var input = new ArrayList<Map<String, Object>>();
        for (var plugin : AppService.objects(declarations)) {
            var skills = new ArrayList<Map<String, Object>>();
            if (!(plugin.get("capabilities") instanceof List<?> capabilities) || capabilities.isEmpty()) {
                throw denied("插件引用须声明受权技能");
            }
            for (var raw : capabilities) {
                if (!(raw instanceof String capability) || !capability.startsWith("SKILL:")
                        || !refs.contains(capability.substring("SKILL:".length()))) {
                    throw denied("插件技能须与当前应用已选的精确版本一致");
                }
                skills.add(Map.of("type", "SKILL", "ref", capability.substring("SKILL:".length())));
            }
            input.add(Map.of("pluginCode", AppService.text(plugin, "pluginCode"),
                    "version", AppService.text(plugin, "version"), "capabilities", skills));
        }
        return read(code, input, port);
    }

    static List<Map<String, Object>> frozen(Object checks) {
        for (var item : Json.read(checks.toString())) {
            if (CHECK.equals(item.path("group").asText()) && item.has(SNAPSHOT)) {
                return AppService.objects(Json.mapper().convertValue(item.path(SNAPSHOT), List.class));
            }
        }
        return List.of();
    }

    static void recheck(String code, List<Map<String, Object>> pins, AppPublicationService.Port port) {
        if (pins.isEmpty()) return;
        var input = new ArrayList<Map<String, Object>>();
        for (var pin : pins) {
            var requested = new LinkedHashMap<String, Object>();
            for (String key : Set.of("pluginCode", "version", "pluginVersionId", "manifestDigest")) {
                requested.put(key, pin.get(key));
            }
            requested.put("capabilities", AppService.objects(pin.get("capabilities")).stream()
                    .map(cap -> Map.of("type", cap.get("type"), "ref", cap.get("ref"), "digest", cap.get("digest")))
                    .toList());
            input.add(requested);
        }
        if (!Json.canonical(pins).equals(Json.canonical(read(code, input, port)))) {
            throw denied("插件冻结版本与当前授权回读不一致");
        }
    }

    private static List<Map<String, Object>> read(String code, List<Map<String, Object>> input,
                                                   AppPublicationService.Port port) {
        var reply = port.remotePost(port.skillUrl(), PATH, Map.of("appCode", code, "plugins", input));
        var pins = AppService.objects(reply.get("plugins"));
        if (!code.equals(reply.get("appCode")) || pins.size() != input.size()) throw incomplete();
        for (int index = 0; index < input.size(); index++) {
            JsonNode expected = Json.tree(input.get(index));
            JsonNode actual = Json.tree(pins.get(index));
            var requested = expected.path("capabilities");
            var capabilities = actual.path("capabilities");
            if (!expected.path("pluginCode").equals(actual.path("pluginCode"))
                    || !expected.path("version").equals(actual.path("version"))
                    || !actual.path("pluginVersionId").isIntegralNumber() || actual.path("pluginVersionId").asLong() <= 0
                    || !sha(actual.path("manifestDigest")) || !sha(actual.path("source").path("packageSha256"))
                    || requested.size() != capabilities.size()) throw incomplete();
            for (int j = 0; j < requested.size(); j++) {
                var cap = capabilities.path(j);
                if (!requested.path(j).path("type").equals(cap.path("type"))
                        || !requested.path(j).path("ref").equals(cap.path("ref")) || !sha(cap.path("digest"))
                        || !cap.path("skillVersionId").isIntegralNumber() || cap.path("skillVersionId").asLong() <= 0
                        || !cap.path("ref").asText().equals(cap.path("skillCode").asText() + "@" + cap.path("skillVersion").asInt())) {
                    throw incomplete();
                }
            }
        }
        return pins;
    }

    private static boolean sha(JsonNode digest) {
        return digest.asText().matches("[a-f0-9]{64}");
    }

    private static PlatformException denied(String message) {
        return new PlatformException(409, "PLUGIN_TOOL_NOT_AUTHORIZED", message);
    }

    private static PlatformException incomplete() {
        return new PlatformException(502, "PLUGIN_RESOLVE_RESPONSE_INVALID", "插件解析回复与原请求不一致");
    }
}
