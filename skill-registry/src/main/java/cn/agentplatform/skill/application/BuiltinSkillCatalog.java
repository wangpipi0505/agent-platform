package cn.agentplatform.skill.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Tenant-side authority for one explicitly enrolled trial application. No catalog row is seeded. */
@Service
public final class BuiltinSkillCatalog {
    private static final Pattern CODE = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Pattern REQUEST = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    private static final String ENTRIES = """
            select b.skill_code, b.skill_version, v.id as skill_version_id, v.sha256,
                   b.enabled, b.display_order, b.revision, b.reason, b.updated_by, b.updated_at,
                   b.emergency_reason, b.emergency_by, b.emergency_at
            from skill.platform_builtin_skill b
            join skill.skill_version v on v.tenant_id=b.tenant_id and v.skill_code=b.skill_code
                  and v.version_no=b.skill_version
            where b.tenant_id=? and b.app_code=?
            """;
    private static final String PILOTS = """
            select tenant_id, app_code, reason, created_by, created_at
            from skill.platform_builtin_skill_pilot where singleton=1
            """;
    private static final RowMapper<Pilot> PILOT_MAPPER = (row, ignored) -> new Pilot(
            row.getString("tenant_id"), row.getString("app_code"), row.getString("reason"),
            row.getString("created_by"), instant(row, "created_at"));
    private static final RowMapper<Entry> ENTRY_MAPPER = (row, ignored) -> new Entry(
            row.getString("skill_code"), row.getInt("skill_version"), row.getLong("skill_version_id"),
            row.getString("sha256"), row.getBoolean("enabled"), row.getInt("display_order"),
            row.getLong("revision"), row.getString("reason"), row.getString("updated_by"),
            instant(row, "updated_at"), row.getString("emergency_reason"), row.getString("emergency_by"),
            instant(row, "emergency_at"));

    public record Enroll(String requestId, String appCode, String reason) {}
    public record VersionChange(String requestId, Long expectedRevision, Integer skillVersion,
                                String skillSha256, Integer displayOrder, String reason) {}
    public record Emergency(String requestId, Long expectedRevision, String action, String reason) {}

    public record Pilot(String tenantId, String appCode, String reason, String createdBy, Instant createdAt) {}
    public record Entry(String skillCode, int skillVersion, long skillVersionId, String skillSha256,
                        boolean enabled, int displayOrder, long revision, String reason, String updatedBy,
                        Instant updatedAt, String emergencyReason, String emergencyBy, Instant emergencyAt) {}
    public record AppDirectory(String appCode, List<Entry> entries) {
        public AppDirectory {
            entries = List.copyOf(entries);
        }
    }
    public record AdminDirectory(Pilot pilot, List<Entry> entries) {
        public AdminDirectory {
            entries = List.copyOf(entries);
        }
    }

    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public BuiltinSkillCatalog(JdbcTemplate db, PlatformTransactionManager transactions) {
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
    }

    public AppDirectory forApplication(Actor actor, String appCode) {
        code(appCode);
        return new AppDirectory(appCode, entries(actor.tenantId(), appCode));
    }

    public AdminDirectory list(Actor actor) {
        actor.requireRole("ADMIN");
        var pilot = db.query(PILOTS + " and tenant_id=?", PILOT_MAPPER, actor.tenantId()).stream()
                .findFirst().orElse(null);
        return new AdminDirectory(pilot, pilot == null ? List.of() : entries(pilot.tenantId(), pilot.appCode()));
    }

    public Pilot enroll(Actor actor, Enroll change) {
        actor.requireRole("ADMIN");
        if (change == null) throw invalid();
        String appCode = code(change.appCode());
        String request = requestId(change.requestId());
        String reason = reason(change.reason());
        String digest = hash("ENROLL", appCode, Map.of("reason", reason));
        return tx.execute(status -> {
            int inserted = db.update("""
                    insert into skill.platform_builtin_skill_pilot(singleton,tenant_id,app_code,reason,created_by)
                    values(1,?,?,?,?) on conflict(singleton) do nothing
                    """, actor.tenantId(), appCode, reason, actor.principalId());
            var pilot = lockedPilot(actor);
            if (!pilot.appCode().equals(appCode)) throw outsidePilot();
            var replay = replay(actor, appCode, request, digest, Pilot.class);
            if (replay != null) return replay;
            if (inserted == 0)
                throw new PlatformException(409, "BUILTIN_PILOT_ALREADY_ENROLLED", "内置技能试点应用已登记");
            audit(actor, appCode, request, null, "ENROLL", digest, reason, null, pilot);
            return pilot;
        });
    }

    public Entry replace(Actor actor, String skillCode, VersionChange change) {
        actor.requireRole("ADMIN");
        if (change == null) throw invalid();
        code(skillCode);
        String request = requestId(change.requestId());
        String reason = reason(change.reason());
        long expectedRevision = expected(change.expectedRevision());
        if (change.skillVersion() == null || change.skillVersion() < 1 || !matches(SHA256, change.skillSha256())
                || change.displayOrder() == null || change.displayOrder() < 0 || change.displayOrder() > 10000) throw invalid();
        String digest = hash("REPLACE", skillCode, Map.of("expectedRevision", expectedRevision,
                "skillVersion", change.skillVersion(), "skillSha256", change.skillSha256(),
                "displayOrder", change.displayOrder(), "reason", reason));
        return mutate(actor, skillCode, request, expectedRevision, "REPLACE", digest, reason, pilot -> {
            exactPublished(actor.tenantId(), skillCode, change.skillVersion(), change.skillSha256());
            db.update("""
                    insert into skill.platform_builtin_skill
                        (tenant_id,app_code,skill_code,skill_version,display_order,revision,reason,updated_by)
                    values(?,?,?,?,?,1,?,?)
                    on conflict(tenant_id,app_code,skill_code) do update set
                        skill_version=excluded.skill_version, display_order=excluded.display_order,
                        revision=platform_builtin_skill.revision+1, reason=excluded.reason,
                        updated_by=excluded.updated_by, updated_at=statement_timestamp()
                    """, actor.tenantId(), pilot.appCode(), skillCode, change.skillVersion(),
                    change.displayOrder(), reason, actor.principalId());
        });
    }

    public Entry emergency(Actor actor, String skillCode, Emergency change) {
        actor.requireRole("ADMIN");
        if (change == null) throw invalid();
        code(skillCode);
        String request = requestId(change.requestId());
        String reason = reason(change.reason());
        long expectedRevision = expected(change.expectedRevision());
        if (expectedRevision < 1 || (!"enable".equals(change.action()) && !"disable".equals(change.action())))
            throw invalid();
        boolean enabled = "enable".equals(change.action());
        String action = enabled ? "ENABLE" : "DISABLE";
        String digest = hash(action, skillCode, Map.of("expectedRevision", expectedRevision, "reason", reason));
        return mutate(actor, skillCode, request, expectedRevision, action, digest, reason, pilot -> {
            if (enabled) {
                var entry = entry(actor.tenantId(), pilot.appCode(), skillCode);
                exactPublished(actor.tenantId(), skillCode, entry.skillVersion(), entry.skillSha256());
            }
            db.update("""
                    update skill.platform_builtin_skill
                    set enabled=?, revision=revision+1, reason=?, updated_by=?, updated_at=statement_timestamp(),
                        emergency_reason=?, emergency_by=?, emergency_at=statement_timestamp()
                    where tenant_id=? and app_code=? and skill_code=?
                    """, enabled, reason, actor.principalId(), reason, actor.principalId(),
                    actor.tenantId(), pilot.appCode(), skillCode);
        });
    }

    private Entry mutate(Actor actor, String code, String request, long expected, String action,
                         String digest, String reason, Consumer<Pilot> change) {
        return tx.execute(status -> {
            // The pilot row serializes the first change on an absent entry and idempotent receipt creation.
            var pilot = lockedPilot(actor);
            String app = pilot.appCode();
            var replay = replay(actor, app, request, digest, Entry.class);
            if (replay != null) return replay;
            var before = entry(actor.tenantId(), app, code);
            long actual = before == null ? 0 : before.revision();
            if (actual != expected)
                throw new PlatformException(409, "BUILTIN_SKILL_REV_CONFLICT", "内置技能目录已更新，请重新读取");
            change.accept(pilot);
            var after = entry(actor.tenantId(), app, code);
            audit(actor, app, request, code, action, digest, reason, before, after);
            return after;
        });
    }

    private Pilot lockedPilot(Actor actor) {
        var pilot = db.query(PILOTS + " for update", PILOT_MAPPER).stream().findFirst().orElse(null);
        if (pilot == null || !pilot.tenantId().equals(actor.tenantId())) throw outsidePilot();
        return pilot;
    }

    private List<Entry> entries(String tenant, String app) {
        return db.query(ENTRIES + " order by b.display_order,b.skill_code", ENTRY_MAPPER, tenant, app);
    }

    private Entry entry(String tenant, String app, String code) {
        return db.query(ENTRIES + " and b.skill_code=?", ENTRY_MAPPER, tenant, app, code).stream()
                .findFirst().orElse(null);
    }

    private void exactPublished(String tenant, String code, int version, String digest) {
        // A concurrent general skill disable/archive waits behind publication verification and audit.
        var exact = db.query("""
                select v.sha256 from skill.skill_version v
                join skill.skill s on s.tenant_id=v.tenant_id and s.code=v.skill_code
                where v.tenant_id=? and v.skill_code=? and v.version_no=? and v.status='PUBLISHED'
                    and s.status='PUBLISHED' and s.kind='TOOL'
                for share of v,s
                """, (row, ignored) -> row.getString(1), tenant, code, version);
        if (exact.size() != 1 || !digest.equals(exact.getFirst()))
            throw new PlatformException(409, "BUILTIN_SKILL_VERSION_UNAVAILABLE", "内置项需要当前租户已发布的工具版本和匹配摘要");
    }

    private <T> T replay(Actor actor, String appCode, String request, String digest, Class<T> type) {
        return db.query("""
                select actor_id, request_sha256, after_state::text from skill.platform_builtin_skill_audit
                where tenant_id=? and app_code=? and request_id=?
                """, (row, ignored) -> {
            if (!actor.principalId().equals(row.getString("actor_id"))
                    || !digest.equals(row.getString("request_sha256")))
                throw new PlatformException(409, "BUILTIN_REQUEST_CONFLICT", "请求编号已用于其他内置技能变更");
            return Json.read(row.getString("after_state"), type);
        }, actor.tenantId(), appCode, request).stream().findFirst().orElse(null);
    }

    private void audit(Actor actor, String app, String request, String code, String action,
                       String digest, String reason, Object before, Object after) {
        db.update("""
                insert into skill.platform_builtin_skill_audit
                    (tenant_id,app_code,request_id,skill_code,action,request_sha256,actor_id,reason,before_state,after_state)
                values(?,?,?,?,?,?,?,?,?::jsonb,?::jsonb)
                """, actor.tenantId(), app, request, code, action, digest, actor.principalId(), reason,
                before == null ? null : Json.write(before), Json.write(after));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static String hash(String action, String target, Map<String, ?> payload) {
        return Digest.sha256(Json.canonical(List.of(action, target, payload)));
    }

    private static String code(String code) {
        if (!matches(CODE, code)) throw invalid();
        return code;
    }

    private static String requestId(String requestId) {
        if (!matches(REQUEST, requestId)) throw invalid();
        return requestId;
    }

    private static String reason(String reason) {
        if (reason == null || reason.isBlank() || reason.strip().length() > 512
                || reason.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return reason.strip();
    }

    private static long expected(Long revision) {
        if (revision == null || revision < 0) throw invalid();
        return revision;
    }

    private static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    private static PlatformException invalid() {
        return new PlatformException(400, "INVALID_BUILTIN_SKILL_REQUEST", "内置技能目录参数无效");
    }

    private static PlatformException outsidePilot() {
        return new PlatformException(403, "BUILTIN_SKILL_PILOT_SCOPE_DENIED", "当前租户或应用不在内置技能试点范围");
    }
}
