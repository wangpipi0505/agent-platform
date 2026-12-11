package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class HostVersionReports {
    private final JdbcTemplate db;
    private final IntegrationConfigReleases releases;
    public HostVersionReports(JdbcTemplate db, IntegrationConfigReleases releases) {
        this.db = db;
        this.releases = releases;
    }

    record Report(String sdkVersion, int appVersion, String releaseId, String digest) {}

    static Report report(JsonNode body) {
        var allowed = Set.of("sdkVersion", "appVersion", "configReleaseId", "digest");
        if (body == null || !body.isObject() || body.size() > allowed.size() ||
                !allowed.containsAll(body.properties().stream().map(Map.Entry::getKey).toList()) ||
                !"1.1.0".equals(body.path("sdkVersion").textValue()) ||
                !body.path("appVersion").isIntegralNumber() || !body.path("appVersion").canConvertToInt() ||
                body.path("appVersion").intValue() < 1) throw invalid();
        String id = body.path("configReleaseId").textValue(), digest = body.path("digest").textValue();
        if (body.has("configReleaseId") || body.has("digest")) {
            if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}") ||
                    digest == null || !digest.matches("[0-9a-f]{64}")) throw invalid();
        }
        return new Report(body.path("sdkVersion").textValue(), body.path("appVersion").intValue(), id, digest);
    }

    private static PlatformException invalid() {
        return new PlatformException(400, "HOST_REPORT_INVALID", "宿主版本回报格式无效");
    }

    public void accept(Actor actor, String appCode, long credentialId, JsonNode body) {
        var environments = actor.attributes().getOrDefault("environment", Set.of());
        var hosts = actor.attributes().getOrDefault("bizSystemCode", Set.of());
        if (environments.size() != 1 || hosts.size() != 1)
            throw new PlatformException(403, "HOST_SCOPE_REQUIRED", "宿主回报需要绑定单个宿主和环境的集成票");
        var r = report(body);
        String environment = environments.iterator().next();
        if (r.releaseId() != null) {
            // Reuse the public projection's live approval and semantic-binding checks.
            var experience = releases.experience(actor, appCode, environment);
            if (!(experience.get("configReleaseRef") instanceof Map<?,?> ref)
                    || !r.releaseId().equals(ref.get("configReleaseId")) || !r.digest().equals(ref.get("digest")))
                throw new PlatformException(409, "HOST_VERSION_UNCONFIRMED", "体验已变化，请重新读取");
            releases.requireActiveBindings(actor, r.releaseId());
        }
        // One statement checks the live credential, exact released version and active profile before recording the ack.
        int rows = db.update("""
            insert into app.assistant_host_report(credential_id,environment,app_version,release_id,experience_rev,sdk_version,reported_at)
            select c.id,?,a.current_version_no,r.release_id,r.experience_rev,?,statement_timestamp()
              from app.integration_credential c
              join app.application a on a.tenant_id=c.tenant_id and a.code=c.app_code
              join app.app_version v on v.tenant_id=a.tenant_id and v.app_code=a.code and v.version_no=a.current_version_no
              left join app.integration_config_release_activation x on x.tenant_id=c.tenant_id and x.app_code=c.app_code and x.scope=?
              left join app.integration_config_release r on r.tenant_id=x.tenant_id and r.release_id=x.release_id
              left join app.integration_profile_revision p on p.tenant_id=r.tenant_id and p.profile_id=r.integration_profile_id
                    and p.profile_rev=r.integration_profile_rev
             where c.id=? and c.tenant_id=? and c.app_code=? and c.biz_system_code=? and c.status='ACTIVE'
               and jsonb_exists(c.claim_limits#>'{attributes,environment}', ?)
               and a.status not in ('DISABLED','ARCHIVED') and a.current_version_no=?
               and ((x.release_id is null and cast(? as text) is null)
                    or (r.status='ACTIVE' and r.release_id=? and r.digest=? and r.app_version=v.version_no
                        and r.candidate_sha256=v.candidate_sha256 and p.biz_system_code=c.biz_system_code and p.environment=x.scope))
            on conflict(credential_id,environment) do update set app_version=excluded.app_version,
                release_id=excluded.release_id,experience_rev=excluded.experience_rev,sdk_version=excluded.sdk_version,
                reported_at=excluded.reported_at
                where app.assistant_host_report.reported_at <= excluded.reported_at
            """, environment, r.sdkVersion(), environment, credentialId,
                actor.tenantId(), appCode, hosts.iterator().next(), environment, r.appVersion(),
                r.releaseId(), r.releaseId(), r.digest());
        if (rows != 1) throw new PlatformException(409, "HOST_VERSION_UNCONFIRMED", "当前授权或版本无法核对，请重新读取");
    }

    public List<Map<String,Object>> list(Actor actor, String code) {
        // Include profiles awaiting a credential, old environment reports, and credentials predating environment limits.
        return db.queryForList("""
            with creds as (select * from app.integration_credential where tenant_id=? and app_code=?),
            hosts as (
                select c.biz_system_code,e.environment from creds c cross join lateral
                    jsonb_array_elements_text(c.claim_limits#>'{attributes,environment}') e(environment)
                union select p.biz_system_code,p.environment from app.integration_profile h
                    join app.integration_profile_revision p on p.tenant_id=h.tenant_id and p.profile_id=h.profile_id
                    and p.profile_rev=h.current_rev where h.tenant_id=? and h.app_code=?
                union select c.biz_system_code,r.environment from creds c join app.assistant_host_report r on r.credential_id=c.id
            ), scopes as (
                select * from hosts union all select c.biz_system_code,null from creds c
                where not exists(select 1 from hosts h where h.biz_system_code=c.biz_system_code)
            )
            select s.biz_system_code as "host",s.environment,r.app_version as "appVersion",
                   r.release_id as "configReleaseId",r.experience_rev as "experienceRev",r.sdk_version as "sdkVersion",
                   r.reported_at as "reportedAt"
              from scopes s left join creds c on c.biz_system_code=s.biz_system_code
              left join app.assistant_host_report r on r.credential_id=c.id and r.environment=s.environment
             order by s.environment,s.biz_system_code
            """, actor.tenantId(), code, actor.tenantId(), code);
    }
}
