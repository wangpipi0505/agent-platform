package cn.agentplatform.app.application;

import cn.agentplatform.app.infra.AppAuthorityTransport;
import cn.agentplatform.app.infra.BundleDeliveryStorage;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class BundleExportService {
    private final JdbcTemplate db;
    private final AppService apps;
    private final AppAuthorityTransport dependencies;
    private final BundleDeliveryStorage deliveries;
    private final String skillUrl;
    private final String monitorUrl;
    private final Set<String> platformOrigins;
    private final String publicationTarget;

    public BundleExportService(JdbcTemplate db, AppService apps, AppAuthorityTransport dependencies,
            BundleDeliveryStorage deliveries,
            @Value("${agent.services.gateway:http://127.0.0.1:18080}") String gatewayUrl,
            @Value("${agent.services.app:http://127.0.0.1:18081}") String appUrl,
            @Value("${agent.services.engine:http://127.0.0.1:18082}") String engineUrl,
            @Value("${agent.services.skill:http://127.0.0.1:18083}") String skillUrl,
            @Value("${agent.services.model:http://127.0.0.1:18084}") String modelUrl,
            @Value("${agent.services.monitor:http://127.0.0.1:18085}") String monitorUrl,
            @Value("${agent.bundle.platform-origins:}") String extraPlatformOrigins,
            @Value("${agent.publish.target-environment:PRODUCTION}") String publicationTarget) {
        this.db = db;
        this.apps = apps;
        this.dependencies = dependencies;
        this.deliveries = deliveries;
        this.skillUrl = skillUrl;
        this.monitorUrl = monitorUrl;
        this.publicationTarget = publicationTarget;
        this.platformOrigins = Stream.concat(Stream.of(gatewayUrl, appUrl, engineUrl, skillUrl, modelUrl, monitorUrl),
                Stream.of(extraPlatformOrigins.split(","))).map(String::strip).filter(value -> !value.isEmpty())
                .map(FrozenBundleSource::origin).collect(Collectors.toUnmodifiableSet());
    }

    public record Receipt(String appCode, int versionNo, String candidateSha256, String profile, String environment,
                          String publishRequestNo, String reportId, String contentDigest, String releaseId,
                          String archiveSha256, long trustVersion, String rootFingerprint, List<String> files) {}

    public Receipt create(Actor actor, String code, int version, String candidateSha, String profile) {
        var selected = new FrozenBundleSource.Selection(actor.tenantId(), code, version, candidateSha, profile);
        var snapshot = (ObjectNode) Json.tree(apps.version(code, version));
        var submitted = db.queryForList("""
                select app_code as "appCode", version_no as "versionNo", draft_rev as "draftRev",
                       request_no as "requestNo", candidate_sha256 as "candidateSha256", 'COMMITTED' as status
                from app.publish_commit where tenant_id=? and app_code=? and version_no=? and candidate_sha256=?
                order by created_at,request_no limit 1
                """, selected.tenant(), code, version, candidateSha);
        if (submitted.size() != 1) throw new PlatformException(
                409, "BUNDLE_SOURCE_VERSION", "该版本缺少匹配候选摘要的已提交发布收据");
        var receipt = Json.tree(submitted.getFirst());
        var proof = FrozenBundleSource.requireVersion(selected, snapshot, receipt);
        if (!"REAL".equals(proof.path("environment").asText()) && !"NON_PRODUCTION".equalsIgnoreCase(publicationTarget)) {
            throw new PlatformException(409, "BUNDLE_SOURCE_ENVIRONMENT", "当前发布环境要求真实来源的评测");
        }
        String prefix = "/internal/agent-bundles/" + code + "/versions/" + version;
        String query = "?candidateSha256=" + candidateSha;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        var evaluation = Json.tree(dependencies.call(monitorUrl, prefix + "/evaluation" + query
                + "&draftRev=" + proof.path("draftRev").asLong() + "&reportId=" + proof.path("evalReportId").asText(),
                null, deadline));
        var resolvedSkills = loadSkills(snapshot, prefix, query, deadline);
        var material = FrozenBundleSource.prepare(selected, snapshot, receipt, evaluation.path("report"),
                evaluation.path("dataset"), resolvedSkills, platformOrigins);
        var delivery = deliveries.publish(actor, material.manifest(), material.files());
        var result = delivery.result();
        db.update("""
                insert into app.offline_bundle_export
                    (tenant_id,app_code,version_no,candidate_sha256,release_id,content_digest,archive_sha256,
                     storage_id,profile,trust_version,created_by)
                values (?,?,?,?,?,?,?,?,?,?,?)
                """, selected.tenant(), code, version, candidateSha, result.releaseId(), result.contentDigest(),
                result.archiveSha256(), delivery.storageId(), result.profile(), result.trustVersion(), actor.principalId());
        return new Receipt(code, version, candidateSha, result.profile(), proof.path("environment").asText(),
                receipt.path("requestNo").asText(), proof.path("evalReportId").asText(), result.contentDigest(),
                result.releaseId(), result.archiveSha256(), result.trustVersion(), delivery.rootFingerprint(),
                BundleDeliveryStorage.FILES);
    }

    private Map<String, JsonNode> loadSkills(JsonNode snapshot, String prefix, String query, long deadline) {
        var refs = snapshot.path("dependencyVersions").path("skillRefs");
        if (!refs.isArray()) throw new PlatformException(409, "BUNDLE_SKILL_CLOSURE", "缺少冻结技能记录");
        boolean flow = "FLOW".equals(snapshot.path("type").asText());
        Map<String, JsonNode> pins = new LinkedHashMap<>();
        for (var ref : refs) {
            String code = ref.path("code").asText();
            String sha = ref.path("sha256").asText();
            var number = ref.path("version");
            if (!code.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}") || !sha.matches("[a-f0-9]{64}")
                    || !number.isIntegralNumber() || !number.canConvertToInt() || number.intValue() < 1) {
                throw new PlatformException(409, "BUNDLE_SKILL_CLOSURE", "冻结技能记录缺少精确版本或摘要");
            }
            var previous = pins.putIfAbsent(code, ref);
            if (previous != null && (!flow || !FrozenBundleSource.sameSkillVersion(previous, ref))) {
                throw new PlatformException(409, "BUNDLE_SKILL_CLOSURE", "同名技能的冻结版本不一致或重复");
            }
        }
        Map<String, JsonNode> skills = new LinkedHashMap<>();
        for (var pin : pins.entrySet()) {
            String code = pin.getKey();
            var number = pin.getValue().path("version");
            String sha = pin.getValue().path("sha256").asText();
            skills.put(code, Json.tree(dependencies.call(skillUrl,
                    prefix + "/skills/" + code + "/" + number.intValue() + query + "&skillSha256=" + sha, null, deadline)));
        }
        return skills;
    }

    public Path download(Actor actor, String code, int version, String candidateSha, String releaseDigest,
                         String filename) {
        if (!releaseDigest.matches("[a-f0-9]{64}") || !BundleDeliveryStorage.FILES.contains(filename))
            throw new PlatformException(404, "BUNDLE_FILE_NOT_FOUND", "交付文件不存在");
        String releaseId = "sha256:" + releaseDigest;
        var rows = db.queryForList("""
                select storage_id,archive_sha256,trust_version from app.offline_bundle_export
                where tenant_id=? and app_code=? and version_no=? and candidate_sha256=? and release_id=?
                """, actor.tenantId(), code, version, candidateSha, releaseId);
        if (rows.size() != 1) throw new PlatformException(404, "BUNDLE_FILE_NOT_FOUND", "交付文件不存在");
        var receipt = rows.getFirst();
        return deliveries.downloadable((UUID) receipt.get("storage_id"), filename, releaseId,
                receipt.get("archive_sha256").toString(), ((Number) receipt.get("trust_version")).longValue());
    }
}
