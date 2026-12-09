package cn.agentplatform.app.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Projection of the existing fixed import and binding record for a claimed discovery job. */
@Service
public final class PluginCapabilityPackageSources {
    private final JdbcTemplate db;

    public PluginCapabilityPackageSources(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> read(String tenant, String packageId, String version) {
        var rows = db.queryForList("""
                select package_sha256,binding_status,resolved_mapping
                from app.capability_package_version
                where tenant_id=? and package_id=? and package_version=?
                """, tenant, packageId, version);
        if (rows.isEmpty()) throw new PlatformException(404, "CAPABILITY_PACKAGE_NOT_FOUND", "固定能力包版本不存在");
        var row = rows.getFirst();
        if (!"RESOLVED".equals(row.get("binding_status")) || row.get("resolved_mapping") == null)
            throw missingBindings();
        JsonNode resolved = Json.read(row.get("resolved_mapping").toString()).path("bindings");
        if (!resolved.isArray() || resolved.isEmpty()) throw missingBindings();
        var bindings = new ArrayList<Map<String, Object>>();
        var unique = new HashSet<Map<String, Object>>();
        for (JsonNode binding : resolved) {
            String code = binding.path("skillCode").asText();
            JsonNode skillVersion = binding.path("version");
            String digest = binding.path("sha256").asText();
            if (!code.matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || !skillVersion.isIntegralNumber()
                    || !skillVersion.canConvertToInt() || skillVersion.intValue() < 1
                    || !digest.matches("[a-f0-9]{64}")) throw missingBindings();
            Map<String, Object> facts = Map.of("skillCode", code, "version", skillVersion.intValue(), "sha256", digest);
            if (unique.add(facts)) bindings.add(facts);
        }
        return Map.of("packageId", packageId, "version", version, "sha256", row.get("package_sha256"),
                "bindings", bindings);
    }

    private static PlatformException missingBindings() {
        return new PlatformException(409, "CAPABILITY_BINDING_REQUIRED", "固定能力包没有完整的已解析技能绑定");
    }
}
