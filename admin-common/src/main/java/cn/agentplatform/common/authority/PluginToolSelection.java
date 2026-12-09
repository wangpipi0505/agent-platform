package cn.agentplatform.common.authority;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Match only an existing frozen skill against the capability selectors chosen by the published workspace. */
public final class PluginToolSelection {
    private PluginToolSelection() {}

    public static List<Map<String, Object>> forTarget(JsonNode plugins, String code, int version, JsonNode contract) {
        var possible = new LinkedHashSet<String>();
        possible.add("SKILL:" + code);
        if (version > 0) possible.add("SKILL:" + code + "@" + version);
        var mcp = contract.path("mcpBinding");
        String connection = mcp.path("connectionCode").asText();
        int revision = mcp.path("revision").asInt();
        if (!connection.isBlank() && revision > 0) {
            possible.add("MCP_CONNECTION:" + connection);
            possible.add("MCP_CONNECTION:" + connection + "@" + revision);
        }
        var result = new LinkedHashSet<Map<String, Object>>();
        for (JsonNode plugin : plugins)
            for (JsonNode capability : plugin.path("capabilities"))
                if (capability.isTextual() && possible.contains(capability.textValue()))
                    result.add(Map.of("pluginCode", plugin.path("pluginCode").asText(),
                            "version", plugin.path("version").asText(), "capabilities", List.of(capability.textValue())));
        return List.copyOf(result);
    }
}
