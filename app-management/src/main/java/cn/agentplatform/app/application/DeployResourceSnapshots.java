package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.DeployResourceRoutes;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class DeployResourceSnapshots {
    private final JdbcTemplate db;

    public DeployResourceSnapshots(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> selector(Actor actor, String appCode, String environment, JsonNode version) {
        DeployResourceRoutes.requireEnvironment(actor, environment);
        var matches = db.queryForList("""
                select r.release_id as "configReleaseId", r.digest as "releaseDigest"
                  from app.integration_config_release_activation a
                  join app.integration_config_release r on r.tenant_id=a.tenant_id and r.release_id=a.release_id
                  join app.integration_profile_revision p on p.tenant_id=r.tenant_id
                    and p.profile_id=r.integration_profile_id and p.profile_rev=r.integration_profile_rev
                  join app.integration_profile head on head.tenant_id=p.tenant_id and head.profile_id=p.profile_id
                 where a.tenant_id=? and a.app_code=? and a.scope=? and p.environment=a.scope
                   and head.app_code=a.app_code
                   and r.app_code=a.app_code and r.activation_scope=a.scope and r.status='ACTIVE'
                   and r.app_version=? and r.candidate_sha256=?
                """, actor.tenantId(), appCode, environment, version.path("versionNo").asInt(),
                version.path("candidateSha256").asText());
        if (matches.size() != 1) throw notFound();
        return matches.getFirst();
    }

    public Map<String, Object> load(Actor actor, String appCode, String releaseId,
            String digest, String environment, boolean requireCurrent) {
        if (environment != null) DeployResourceRoutes.requireEnvironment(actor, environment);
        if (releaseId == null && digest == null
                || releaseId != null && !releaseId.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
                || digest != null && !digest.matches("[a-f0-9]{64}"))
            throw new PlatformException(400, "INVALID_INPUT", "请提供有效的发布标识或摘要");
        String selector = releaseId == null ? "r.digest=?" : "r.release_id=?";
        var releases = db.queryForList("""
                select r.release_id,r.digest,r.app_version,r.candidate_sha256,r.manifest_revision,
                       r.manifest_digest,r.activation_scope,r.integration_profile_id,r.integration_profile_rev,
                       r.connection_profile_refs::text as connections,r.status,p.environment as profile_environment,
                       head.app_code as profile_app,head.status as profile_status,
                       a.current_version_no,a.status as app_status,active.release_id as active_release_id,
                       m.digest as stored_manifest_digest,m.manifest::text as manifest,
                       v.candidate_sha256 as stored_candidate,v.snapshot::text as snapshot
                  from app.integration_config_release r
                  join app.application a on a.tenant_id=r.tenant_id and a.code=r.app_code
                  join app.app_version v on v.tenant_id=r.tenant_id and v.app_code=r.app_code
                    and v.version_no=r.app_version
                  join app.integration_profile_revision p on p.tenant_id=r.tenant_id
                    and p.profile_id=r.integration_profile_id and p.profile_rev=r.integration_profile_rev
                  join app.integration_profile head on head.tenant_id=p.tenant_id and head.profile_id=p.profile_id
                  left join app.integration_config_release_activation active on active.tenant_id=r.tenant_id
                    and active.app_code=r.app_code and active.scope=r.activation_scope
                  left join app.workspace_manifest m on m.tenant_id=r.tenant_id and m.app_code=r.app_code
                    and m.revision=r.manifest_revision
                 where r.tenant_id=? and r.app_code=? and r.status in ('ACTIVE','SUPERSEDED') and
                """ + selector, actor.tenantId(), appCode, releaseId == null ? digest : releaseId);
        if (releases.isEmpty()) throw notFound();
        var matching = releases.stream()
                .filter(row -> environment == null || environment.equals(row.get("activation_scope")))
                .toList();
        if (matching.size() != 1) throw mismatch();
        var release = matching.getFirst();
        String boundEnvironment = (String) release.get("activation_scope");
        DeployResourceRoutes.requireEnvironment(actor, boundEnvironment);
        if (digest != null && !digest.equals(release.get("digest"))
                || !boundEnvironment.equals(release.get("profile_environment")) || !appCode.equals(release.get("profile_app"))
                || !Objects.equals(release.get("candidate_sha256"), release.get("stored_candidate"))
                || requireCurrent && (!"ACTIVE".equals(release.get("status"))
                    || !Objects.equals(release.get("release_id"), release.get("active_release_id"))
                    || !Objects.equals(release.get("app_version"), release.get("current_version_no"))
                    || !"PUBLISHED".equals(release.get("app_status")))) throw mismatch();

        JsonNode manifest = null;
        if (release.get("manifest_revision") != null) {
            String manifestDigest = (String) release.get("manifest_digest");
            if (release.get("manifest") == null || !Objects.equals(manifestDigest, release.get("stored_manifest_digest")))
                throw unavailable();
            manifest = Json.read((String) release.get("manifest"));
            if (!manifest.isObject() || !Digest.sha256(Json.canonical(manifest)).equals(manifestDigest))
                throw unavailable();
        }
        var bindings = Json.mapper().createArrayNode();
        bindings.addObject().put("kind", "integration-profile")
                .put("profileId", (String) release.get("integration_profile_id"))
                .put("profileRev", ((Number) release.get("integration_profile_rev")).intValue())
                .put("environment", boundEnvironment);
        var checks = new ArrayList<Map<String, String>>();
        if (!"APPROVED".equals(release.get("profile_status"))) {
            checks.add(check("INTEGRATION_PROFILE", release.get("integration_profile_id") + "@"
                    + release.get("integration_profile_rev"), "DISABLED", "INTEGRATION_PROFILE_DISABLED"));
        }
        for (var connection : Json.read((String) release.get("connections"))) {
            checkConnection(actor, boundEnvironment, connection, bindings, checks);
        }
        if (manifest != null) {
            for (var rule : manifest.path("rules")) checkRule(actor, appCode, rule.asText(), checks);
            var model = manifest.path("model");
            checkTemplate(actor, model.path("defaultBinding"), checks);
            for (var binding : model.path("nodeBindings")) checkTemplate(actor, binding, checks);
        }
        var version = Json.read((String) release.get("snapshot"));
        for (var template : version.path("config").path("promptRefs")) checkExactTemplate(actor, template, checks);
        var tools = db.queryForList("""
                select skill_code as "skillCode", skill_version as version from app.skill_reference
                 where tenant_id=? and app_code=? and app_version_no=?
                 order by skill_code,skill_version
                """, actor.tenantId(), appCode, release.get("app_version"));
        var models = Json.mapper().createArrayNode();
        for (var item : version.path("dependencyVersions").path("modelRefs")) {
            var entry = item.path("entry");
            models.addObject().put("modelEntryId", item.path("modelEntryId").asLong())
                    .put("providerCode", entry.path("provider").path("code").asText())
                    .put("modelName", entry.path("modelName").asText())
                    .set("modelBindingRef", item.path("modelBindingRef"));
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("appCode", appCode);
        out.put("configReleaseId", release.get("release_id"));
        out.put("releaseDigest", release.get("digest"));
        out.put("appVersion", release.get("app_version"));
        out.put("candidateSha256", release.get("candidate_sha256"));
        out.put("manifestRevision", release.get("manifest_revision"));
        out.put("manifestDigest", release.get("manifest_digest"));
        out.put("manifest", manifest);
        out.put("environment", boundEnvironment);
        out.put("environmentBindingRevs", bindings);
        out.put("appResourceChecks", checks);
        out.put("modelReferences", models);
        out.put("skillReferences", tools);
        return out;
    }

    private void checkConnection(Actor actor, String environment, JsonNode ref,
            com.fasterxml.jackson.databind.node.ArrayNode bindings, List<Map<String, String>> checks) {
        String profileId = ref.path("profileId").asText();
        int profileRev = ref.path("profileRev").asInt();
        String bindingId = ref.path("bindingId").asText();
        int bindingRev = ref.path("bindingRev").asInt();
        String label = profileId + "@" + profileRev + (bindingId.isBlank() ? "" : "/" + bindingId + "@" + bindingRev);
        if (profileId.isBlank() || profileRev < 1 || bindingId.isBlank() || bindingRev < 1) {
            checks.add(check("CONNECTION", label, "MISSING", "CONNECTION_BINDING_UNPINNED"));
            return;
        }
        if (!environment.equals(ref.path("environment").asText(environment))) throw mismatch();
        var rows = db.queryForList("""
                select b.status,b.current_rev,p.status as profile_status,p.current_rev as profile_current_rev,
                       r.environment
                  from app.environment_binding_revision r
                  join app.environment_binding b on b.tenant_id=r.tenant_id and b.binding_id=r.binding_id
                  join app.connection_profile p on p.tenant_id=r.tenant_id and p.profile_id=r.connection_profile_id
                 where r.tenant_id=? and r.binding_id=? and r.binding_rev=? and r.connection_profile_id=?
                   and r.connection_profile_rev=?
                """, actor.tenantId(), bindingId, bindingRev, profileId, profileRev);
        if (!rows.isEmpty() && !environment.equals(rows.getFirst().get("environment"))) throw mismatch();
        var pinned = ((com.fasterxml.jackson.databind.node.ObjectNode) ref).deepCopy();
        pinned.put("kind", "connection-profile").put("environment", environment);
        bindings.add(pinned);
        if (rows.isEmpty()) checks.add(check("CONNECTION", label, "MISSING", "CONNECTION_BINDING_NOT_FOUND"));
        else {
            var row = rows.getFirst();
            boolean enabled = "APPROVED".equals(row.get("status")) && "APPROVED".equals(row.get("profile_status"))
                    && Objects.equals(row.get("current_rev"), bindingRev)
                    && Objects.equals(row.get("profile_current_rev"), profileRev);
            checks.add(check("CONNECTION", label, enabled ? "OK" : "DISABLED",
                    enabled ? "CONNECTION_BINDING_APPROVED" : "CONNECTION_BINDING_DISABLED"));
        }
    }

    private void checkRule(Actor actor, String appCode, String ref, List<Map<String, String>> checks) {
        String[] parts = ref.split("@", -1);
        var rows = parts.length != 2 ? List.<Map<String, Object>>of() : db.queryForList("""
                select r.status,v.status as version_status from app.rule_asset r
                  join app.rule_asset_version v on v.tenant_id=r.tenant_id and v.rule_code=r.code
                 where r.tenant_id=? and r.code=? and v.version_no::text=?
                   and (r.scope->>'app' is null or r.scope->>'app'=?)
                """, actor.tenantId(), parts[0], parts[1], appCode);
        if (rows.isEmpty()) checks.add(check("RULE", ref, "MISSING", "RULE_VERSION_NOT_FOUND"));
        else {
            var row = rows.getFirst();
            boolean enabled = "ENABLED".equals(row.get("status")) && "PUBLISHED".equals(row.get("version_status"));
            checks.add(check("RULE", ref, enabled ? "OK" : "DISABLED", enabled ? "RULE_ENABLED" : "RULE_DISABLED"));
        }
    }

    private void checkTemplate(Actor actor, JsonNode binding, List<Map<String, String>> checks) {
        var template = binding.path("promptTemplateRef");
        if (template.isMissingNode()) return;
        checkExactTemplate(actor, template, checks);
    }

    private void checkExactTemplate(Actor actor, JsonNode template, List<Map<String, String>> checks) {
        String code = template.path("code").asText();
        int version = template.path("version").asInt();
        var rows = db.queryForList("""
                select sha256,status from app.prompt_template_version
                 where tenant_id=? and template_code=? and version_no=?
                """, actor.tenantId(), code, version);
        String digest = template.path("digest").asText(template.path("sha256").asText(""));
        boolean match = !rows.isEmpty() && (digest.isEmpty() || digest.equals(rows.getFirst().get("sha256")));
        String status = !match ? "MISSING" : "PUBLISHED".equals(rows.getFirst().get("status")) ? "OK" : "DISABLED";
        checks.add(check("TEMPLATE", code + "@" + version, status, "TEMPLATE_" + status));
    }

    private static Map<String, String> check(String kind, String ref, String status, String reason) {
        return Map.of("kind", kind, "ref", ref, "status", status, "stage", "ADMISSION", "reasonCode", reason);
    }

    private static PlatformException notFound() {
        return new PlatformException(404, "CONFIG_RELEASE_NOT_FOUND", "未找到指定的配置发布");
    }

    private static PlatformException mismatch() {
        return new PlatformException(409, "RELEASE_DIGEST_MISMATCH", "配置发布的标识、环境或版本不匹配");
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "RUN_CONFIG_UNAVAILABLE", "发布固定清单不可用");
    }
}
