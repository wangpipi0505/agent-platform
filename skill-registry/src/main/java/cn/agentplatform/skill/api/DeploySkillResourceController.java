package cn.agentplatform.skill.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityProperties;
import cn.agentplatform.common.authority.DeployResourceRoutes;
import cn.agentplatform.skill.application.SkillCatalog;
import cn.agentplatform.skill.application.PluginCapabilityResolver;
import cn.agentplatform.skill.application.McpConnectionRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

@RestController
public class DeploySkillResourceController {
    private final JdbcTemplate db;
    private final SkillCatalog catalog;
    private final PluginCapabilityResolver plugins;
    private final McpConnectionRegistry mcpConnections;
    private final AuthorityProperties authority;

    public DeploySkillResourceController(JdbcTemplate db, SkillCatalog catalog, PluginCapabilityResolver plugins,
            McpConnectionRegistry mcpConnections, AuthorityProperties authority) {
        this.db = db;
        this.catalog = catalog;
        this.plugins = plugins;
        this.mcpConnections = mcpConnections;
        this.authority = authority;
    }

    @PostMapping("/internal/deploy/resources/check")
    public Object resources(@RequestBody JsonNode request) {
        var actor = Actor.current();
        var app = request.path("appCode").asText();
        if ("iam".equals(authority.mode()))
            DeployResourceRoutes.requireReceiver("skill", DeployResourceRoutes.SKILL, app);
        DeployResourceRoutes.requireEnvironment(actor, request.path("environment").textValue());
        var resources = request.path("resources");
        if (!resources.isArray() || resources.size() > 128)
            throw new PlatformException(400, "INVALID_INPUT", "无效技能资源清单");
        var checks = new ArrayList<Map<String, String>>();
        for (var resource : resources) {
            String kind = resource.path("kind").asText();
            String ref = resource.path("ref").asText();
            if (ref.isBlank() || ref.length() > 192)
                throw new PlatformException(400, "INVALID_INPUT", "无效技能资源引用");
            checks.add(switch (kind) {
                case "GUIDE", "SKILL" -> skill(actor, kind, ref);
                case "PLUGIN" -> plugin(actor, app, ref, resource.path("capabilities"));
                case "MCP" -> mcp(actor, ref);
                default -> throw new PlatformException(400, "INVALID_INPUT", "无效技能资源类型");
            });
        }
        return ApiResponse.ok(Map.of("resources", checks));
    }

    private Map<String, String> skill(Actor actor, String kind, String ref) {
        String[] key = ref.split("@", -1);
        if (key.length != 2 || !key[1].matches("[1-9][0-9]{0,8}"))
            return result(kind, ref, "MISSING", "SKILL_VERSION_INVALID");
        var states = db.queryForList("""
                select s.kind,s.status,v.status as version_status from skill.skill s
                  join skill.skill_version v on v.tenant_id=s.tenant_id and v.skill_code=s.code
                 where s.tenant_id=? and s.code=? and v.version_no=?
                """, actor.tenantId(), key[0], Integer.parseInt(key[1]));
        if (states.isEmpty()) return result(kind, ref, "MISSING", "SKILL_VERSION_NOT_FOUND");
        var state = states.getFirst();
        if (!(kind.equals("GUIDE") ? "GUIDE" : "TOOL").equals(state.get("kind")))
            return result(kind, ref, "MISSING", "SKILL_KIND_MISMATCH");
        if (!"PUBLISHED".equals(state.get("version_status"))
                || Set.of("DISABLED", "ARCHIVED").contains(state.get("status")))
            return result(kind, ref, "DISABLED", "SKILL_VERSION_DISABLED");
        if ("SKILL".equals(kind)) {
            try {
                var contract = catalog.registeredVersion(key[0], Integer.valueOf(key[1]));
                mcpConnections.requireExecutable(contract);
            } catch (PlatformException failure) {
                String status = failure.status() == 403 ? "NO_AUTH"
                        : "MCP_CONNECTION_DISABLED".equals(failure.code()) ? "DISABLED" : "MISSING";
                return result(kind, ref, status, failure.code());
            }
        }
        return result(kind, ref, "OK", "SKILL_VERSION_READY");
    }

    private Map<String, String> plugin(Actor actor, String app, String ref, JsonNode requested) {
        String[] key = ref.split("@", -1);
        if (key.length != 2 || !requested.isArray() || requested.size() > 128)
            return result("PLUGIN", ref, "MISSING", "PLUGIN_REFERENCE_INVALID");
        var resolved = plugins.resolvePlugins(actor.tenantId(), app, Json.tree(java.util.List.of(Map.of(
                "pluginCode", key[0], "version", key[1], "capabilities", requested)))).getFirst();
        String status = resolved.get("status").toString();
        if ("OK".equals(status))
            for (var target : Json.tree(resolved.get("targets"))) {
                if (!"MCP_CONNECTION".equals(target.path("type").asText())) continue;
                var connection = mcp(actor, target.path("code").asText() + "@" + target.path("revision").asInt());
                if (!"OK".equals(connection.get("status")))
                    return result("PLUGIN", ref, connection.get("status"), connection.get("reasonCode"));
            }
        String reason = switch (status) {
            case "OK" -> "PLUGIN_GRANT_ACTIVE";
            case "DISABLED" -> "PLUGIN_VERSION_DISABLED";
            case "NO_AUTH" -> "PLUGIN_GRANT_REQUIRED";
            default -> "PLUGIN_VERSION_NOT_FOUND";
        };
        return result("PLUGIN", ref, status, reason);
    }

    private Map<String, String> mcp(Actor actor, String ref) {
        String[] key = ref.split("@", -1);
        var rows = db.queryForList("""
                select status,revision,batch_no,last_test_result::text as probe from skill.mcp_connection
                 where tenant_id=? and code=?
                """, actor.tenantId(), key[0]);
        if (rows.isEmpty()) return result("MCP", ref, "MISSING", "MCP_CONNECTION_NOT_FOUND");
        var row = rows.getFirst();
        if (!"ACTIVE".equals(row.get("status"))) return result("MCP", ref, "DISABLED", "MCP_CONNECTION_DISABLED");
        if (key.length == 2 && !row.get("revision").toString().equals(key[1]))
            return result("MCP", ref, "MISSING", "MCP_CONNECTION_REVISION_STALE");
        if (row.get("probe") != null && !Json.read(row.get("probe").toString()).path("ok").asBoolean())
            return result("MCP", ref, "CONNECTION_FAILED", "MCP_CONNECTION_PROBE_FAILED");
        if (((Number) row.get("batch_no")).longValue() < 1)
            return result("MCP", ref, "MISSING", "MCP_DIRECTORY_NOT_FOUND");
        return result("MCP", ref, "OK", "MCP_DIRECTORY_ACTIVE");
    }

    private static Map<String, String> result(String kind, String ref, String status, String reason) {
        return Map.of("kind", kind, "ref", ref, "status", status, "stage", "ADMISSION", "reasonCode", reason);
    }
}
