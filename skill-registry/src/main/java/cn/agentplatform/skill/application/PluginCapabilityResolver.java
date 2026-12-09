package cn.agentplatform.skill.application;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** The registry owns plugin and capability facts for both publication and execution. */
@Service
public final class PluginCapabilityResolver {
    private final JdbcTemplate db;

    public PluginCapabilityResolver(JdbcTemplate db) {
        this.db = db;
    }

    Map<String, Object> resolve(String tenant, String type, String ref, String digest, boolean live) {
        if (!digest.matches("[a-f0-9]{64}")) throw missing();
        String[] parts = ref.split("@", -1);
        if (!parts[0].matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || parts.length > 2
                || parts.length == 2 && !parts[1].matches("[1-9][0-9]{0,9}")) throw missing();
        Integer version = parts.length == 2 ? Integer.valueOf(parts[1]) : null;
        return switch (type) {
            case "SKILL", "GUIDE_BUNDLE" -> readSkill(tenant, type, parts[0], version, digest, live);
            case "MCP_CONNECTION" -> readConnection(tenant, parts[0], version, digest, live);
            default -> throw missing();
        };
    }

    private Map<String, Object> readSkill(String tenant, String type, String code, Integer version,
                                          String digest, boolean live) {
        String kind = "SKILL".equals(type) ? "TOOL" : "GUIDE";
        var rows = db.queryForList("""
                select v.version_no,s.status from skill.skill_version v
                join skill.skill s on s.tenant_id=v.tenant_id and s.code=v.skill_code
                where v.tenant_id=? and v.skill_code=? and v.sha256=? and s.kind=?
                  and v.status in ('PUBLISHED','ARCHIVED') and (?::integer is null or v.version_no=?)
                order by v.version_no limit 2
                """, tenant, code, digest, kind, version, version);
        if (rows.size() != 1) throw missing();
        var target = rows.getFirst();
        if (live && !"PUBLISHED".equals(target.get("status"))) throw disabled();
        return Map.of("type", type, "code", code, "version", target.get("version_no"), "digest", digest);
    }

    private Map<String, Object> readConnection(String tenant, String code, Integer revision, String digest, boolean live) {
        var rows = db.queryForList("""
                select revision,transport,status,batch_no from skill.mcp_connection
                where tenant_id=? and code=?
                """, tenant, code);
        if (rows.isEmpty()) throw missing();
        var target = rows.getFirst();
        String transport = target.get("transport").toString();
        int current = ((Number) target.get("revision")).intValue();
        if (revision != null && revision != current || !connectionDigest(code, current, transport).equals(digest))
            throw missing();
        if (live && (!"ACTIVE".equals(target.get("status")) || ((Number) target.get("batch_no")).longValue() == 0))
            throw disabled();
        return Map.of("type", "MCP_CONNECTION", "code", code, "revision", current,
                "transport", transport, "digest", digest);
    }

    public static String connectionDigest(String code, int revision, String transport) {
        return Digest.sha256(Json.canonical(Map.of("connectionCode", code, "revision", revision, "transport", transport)));
    }

    public List<Map<String, Object>> resolvePlugins(String tenant, String appCode, JsonNode requests) {
        return resolvePlugins(tenant, appCode, requests, Json.object().missingNode());
    }

    public List<Map<String, Object>> resolvePlugins(String tenant, String appCode, JsonNode requests, JsonNode target) {
        if (appCode == null || appCode.isBlank() || appCode.length() > 64 || !requests.isArray() || requests.size() > 100)
            throw new PlatformException(400, "INVALID_PLUGIN_REQUEST", "插件解析须指定工作区和固定插件版本引用");
        if (!target.isMissingNode() && (!target.isObject() || !target.path("code").asText().matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                || !target.path("version").isIntegralNumber() || target.path("version").asInt(0) < 1
                || !target.path("digest").asText().matches("[a-f0-9]{64}")))
            throw new PlatformException(400, "INVALID_PLUGIN_REQUEST", "插件执行检查须指定固定技能版本和摘要");
        var results = new ArrayList<Map<String, Object>>();
        for (JsonNode plugin : requests) {
            String code = plugin.path("pluginCode").asText();
            String version = plugin.path("version").asText();
            JsonNode selections = plugin.path("capabilities");
            if (code.isBlank() || code.length() > 64 || version.isBlank() || version.length() > 64
                    || !selections.isArray() || selections.size() > 100)
                throw new PlatformException(400, "INVALID_PLUGIN_REQUEST", "插件版本或能力选择无效");
            var result = resolvePlugin(tenant, appCode, code, version, selections);
            if (!target.isMissingNode() && "OK".equals(result.get("status"))
                    && !includesTarget(tenant, Json.tree(result.get("targets")), target)) {
                result.put("status", "NO_AUTH");
                result.remove("targets");
            }
            results.add(result);
        }
        return List.copyOf(results);
    }

    private boolean includesTarget(String tenant, JsonNode bindings, JsonNode target) {
        Map<String, Object> skill = null;
        for (JsonNode binding : bindings) {
            String type = binding.path("type").asText();
            if ("SKILL".equals(type) && binding.path("code").equals(target.path("code"))
                    && binding.path("version").equals(target.path("version"))
                    && binding.path("digest").equals(target.path("digest"))) return true;
            if (!"MCP_CONNECTION".equals(type)) continue;
            if (skill == null) {
                var rows = db.queryForList("""
                        select v.contract from skill.skill_version v join skill.skill s
                        on v.tenant_id=s.tenant_id and v.skill_code=s.code
                        where v.tenant_id=? and v.skill_code=? and v.version_no=? and v.sha256=?
                          and v.status in ('PUBLISHED','ARCHIVED') and s.status='PUBLISHED' and s.kind='TOOL'
                        """, tenant, target.path("code").asText(), target.path("version").asInt(), target.path("digest").asText());
                skill = rows.isEmpty() ? Map.of() : rows.getFirst();
            }
            var mcp = Json.read(Objects.toString(skill.get("contract"), "{}")).path("mcpBinding");
            if (!mcp.path("connectionCode").equals(binding.path("code"))
                    || !mcp.path("revision").equals(binding.path("revision"))
                    || !mcp.path("transport").equals(binding.path("transport"))) continue;
            Long reviewed = db.queryForObject("""
                    select count(*) from skill.mcp_tool_snapshot where tenant_id=? and connection_code=?
                    and connection_revision=? and batch_no=? and tool_name=? and schema_digest=?
                    and status='AUTHORIZED' and skill_draft_ref=?
                    """, Long.class, tenant, mcp.path("connectionCode").asText(), mcp.path("revision").asInt(),
                    mcp.path("batchNo").asLong(), mcp.path("toolName").asText(), mcp.path("schemaDigest").asText(),
                    target.path("code").asText() + "@" + target.path("version").asInt());
            if (reviewed != null && reviewed == 1) return true;
        }
        return false;
    }

    private Map<String, Object> resolvePlugin(String tenant, String appCode, String code, String version, JsonNode selections) {
        var result = new LinkedHashMap<String, Object>();
        result.put("pluginCode", code);
        result.put("version", version);
        var rows = db.queryForList("""
                select v.status,v.manifest_digest,v.capabilities,p.status as plugin_status,s.status as source_status,
                coalesce((select jsonb_agg(g.capabilities) from skill.plugin_grant g
                    where g.plugin_version_id=v.id and g.status='GRANTED'
                    and ((g.grantee_type='TENANT' and g.grantee_code=v.tenant_id)
                      or (g.grantee_type='WORKSPACE' and g.grantee_code=?))), '[]'::jsonb)::text as live_grants
                from skill.plugin_version v join skill.plugin p on p.id=v.plugin_id and p.tenant_id=v.tenant_id
                join skill.plugin_source s on s.id=v.source_id and s.tenant_id=v.tenant_id
                where v.tenant_id=? and p.code=? and v.version=?
                """, appCode, tenant, code, version);
        if (rows.isEmpty()) {
            result.put("status", "MISSING");
            return result;
        }
        var row = rows.getFirst();
        result.put("manifestDigest", row.get("manifest_digest"));
        if (!"ENABLED".equals(row.get("status")) || !"ACTIVE".equals(row.get("plugin_status"))
                || !"ACTIVE".equals(row.get("source_status"))) {
            result.put("status", "DISABLED");
            return result;
        }
        // Read the version, source state and grants from one PostgreSQL snapshot for this decision.
        JsonNode grants = Json.read(row.get("live_grants").toString());
        JsonNode declared = Json.read(row.get("capabilities").toString());
        var targets = new ArrayList<Map<String, Object>>();
        for (JsonNode selection : selections) {
            JsonNode member = null;
            for (JsonNode candidate : declared)
                if (selector(candidate).equals(selection.asText())) { member = candidate; break; }
            if (member == null || !covers(grants, member)) {
                result.put("status", "NO_AUTH");
                result.put("reasonRef", selection.asText());
                return result;
            }
            try {
                var target = new LinkedHashMap<>(resolve(tenant, member.path("type").asText(),
                        member.path("ref").asText(), member.path("digest").asText(), true));
                target.put("selector", selection.asText());
                targets.add(target);
            } catch (PlatformException invalid) {
                result.put("status", "PLUGIN_CAPABILITY_DISABLED".equals(invalid.code()) ? "DISABLED" : "MISSING");
                result.put("reasonRef", selection.asText());
                return result;
            }
        }
        if (selections.isEmpty() && grants.isEmpty()) {
            result.put("status", "NO_AUTH");
            return result;
        }
        result.put("status", "OK");
        result.put("targets", targets);
        return result;
    }

    static String selector(JsonNode capability) {
        return capability.path("type").asText() + ":" + capability.path("ref").asText();
    }

    private static boolean covers(JsonNode grants, JsonNode member) {
        for (JsonNode grant : grants)
            for (JsonNode capability : grant)
                if (Objects.equals(capability, member)) return true;
        return false;
    }

    private static PlatformException missing() {
        return new PlatformException(422, "PLUGIN_CAPABILITY_UNRESOLVED", "插件能力未解析到唯一的固定资产版本");
    }

    private static PlatformException disabled() {
        return new PlatformException(422, "PLUGIN_CAPABILITY_DISABLED", "插件能力所引用的资产已停用或尚未就绪");
    }
}
