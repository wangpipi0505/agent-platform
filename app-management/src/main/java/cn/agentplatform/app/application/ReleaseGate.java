package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.TraceContextFilter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReleaseGate {
    public static final String CAPABILITY = "release.authorize";
    private static final int MAX_MANIFEST_BYTES = 1024 * 1024;
    private final JdbcTemplate db;
    private final PlatformAccessService access;
    private final TransactionTemplate tx;
    private final TransactionTemplate independentAudit;
    private final String mode;
    private final Path manifest;
    private final String policyRevision;

    public ReleaseGate(JdbcTemplate db, PlatformAccessService access, PlatformTransactionManager manager,
            @Value("${agent.release-gate.mode:LEGACY}") String mode,
            @Value("${agent.release-gate.manifest:}") String manifest,
            @Value("${agent.release-gate.policy-revision:v1}") String policyRevision) {
        if (!List.of("DATA", "STRICT", "LEGACY").contains(mode)
                || !policyRevision.matches("[A-Za-z0-9_.-]{1,64}"))
            throw new IllegalArgumentException("Invalid release gate configuration");
        this.db = db;
        this.access = access;
        this.tx = new TransactionTemplate(manager);
        this.independentAudit = new TransactionTemplate(manager);
        independentAudit.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.mode = mode;
        this.manifest = manifest.isBlank() ? null : Path.of(manifest);
        this.policyRevision = policyRevision;
    }

    public record Scope(String type, String id) {
        public Scope {
            if (!("PLATFORM".equals(type) && "platform".equals(id))
                    && !("APP".equals(type) && id != null && id.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")))
                throw new PlatformException(400, "RELEASE_SCOPE_INVALID", "发布范围无效");
        }

        public String appCode() { return "APP".equals(type) ? id : null; }
    }

    public record Decision(long id, String decision, String digest, String decidedBy, Instant decidedAt,
                           Instant validUntil, String policyRevision) {}
    public record State(String state, String reason, Scope scope, Long decisionId, String decidedBy,
                        Instant validUntil, String digestPrefix, String evidenceManifestSha256, String policyRevision) {}

    public State inspect(Actor actor, Scope scope) {
        if (!access.scope(actor, CAPABILITY).allows(scope.appCode()))
            access.require(actor, PlatformAccessService.PUBLISH, scope.appCode());
        return state(actor, scope);
    }

    public Decision decide(Actor actor, Scope scope, String decision, String digest, Instant expires) {
        access.require(actor, CAPABILITY, scope.appCode());
        boolean accepted = "ACCEPTED".equals(decision);
        if ((!accepted && !"REVOKED".equals(decision)) || digest == null || !digest.matches("[a-f0-9]{64}")
                || accepted != (expires != null))
            throw new PlatformException(400, "RELEASE_DECISION_INVALID", "发布决策或证据摘要无效");
        return tx.execute(status -> {
            lock(actor.tenantId(), scope);
            access.require(actor, CAPABILITY, scope.appCode());
            var active = active(actor.tenantId(), scope);
            if (active != null && digest.equals(active.digest())) {
                if (decision.equals(active.decision())) return active;
                if (accepted) throw new PlatformException(409, "RELEASE_DECISION_CONFLICT", "撤销后重新判定需要新证据");
            }
            Instant now = Objects.requireNonNull(db.queryForObject("select clock_timestamp()", OffsetDateTime.class)).toInstant();
            if ((accepted && !expires.isAfter(now)) || !accepted && (active == null || !digest.equals(active.digest())))
                throw new PlatformException(409, "RELEASE_DECISION_CONFLICT", "有效期或撤销目标已变化");
            if (active != null) db.update("update app.release_authorization set status='SUPERSEDED' where id=?", active.id());
            long id = Objects.requireNonNull(db.queryForObject("""
                    insert into app.release_authorization(tenant_id,scope_type,scope_id,decision,evidence_manifest_sha256,
                        decided_by,decided_at,valid_until,policy_revision,status)
                    values (?,?,?,?,?,?,?,?,?,'ACTIVE') returning id
                    """, Long.class, actor.tenantId(), scope.type(), scope.id(), decision, digest, actor.principalId(),
                    now.atOffset(ZoneOffset.UTC), expires == null ? null : expires.atOffset(ZoneOffset.UTC), policyRevision));
            var recorded = new Decision(id, decision, digest, actor.principalId(), now, expires, policyRevision);
            audit(actor, recorded, decision);
            return recorded;
        });
    }

    /** Reject before dependency calls, then recheck under the scope lock inside publication. */
    public void requirePublication(Actor actor, String appCode) {
        if ("LEGACY".equals(mode)) return;
        var scope = new Scope("APP", appCode);
        if (TransactionSynchronizationManager.isActualTransactionActive()) lock(actor.tenantId(), scope);
        State state = state(actor, scope);
        if (!"RELEASABLE".equals(state.state()))
            throw new PlatformException(409, "RELEASE_GATE_BLOCKED", state.reason());
    }

    private State state(Actor actor, Scope scope) {
        var active = active(actor.tenantId(), scope);
        String reason = null;
        if (active == null) reason = "NO_RECORD";
        else if ("REVOKED".equals(active.decision())) reason = "REVOKED";
        else if (!Boolean.TRUE.equals(db.queryForObject("select ?::timestamptz > clock_timestamp()",
                Boolean.class, active.validUntil().atOffset(ZoneOffset.UTC)))) reason = "EXPIRED";
        else if (!active.digest().equals(manifestDigest())) {
            reason = "DIGEST_MISMATCH";
            independentAudit.executeWithoutResult(status -> audit(actor, active, "DIGEST_MISMATCH"));
        }
        return new State(reason == null ? "RELEASABLE" : "BLOCKED", reason, scope,
                active == null ? null : active.id(), active == null ? null : active.decidedBy(),
                active == null ? null : active.validUntil(), active == null ? null : active.digest().substring(0, 12),
                active == null ? null : active.digest(), policyRevision);
    }

    private Decision active(String tenant, Scope scope) {
        return db.query("""
                select id,decision,evidence_manifest_sha256,decided_by,decided_at,valid_until,policy_revision
                from app.release_authorization
                where tenant_id=? and scope_type=? and scope_id=? and policy_revision=? and status='ACTIVE'
                """, (row, n) -> {
            var until = row.getObject("valid_until", OffsetDateTime.class);
            return new Decision(row.getLong("id"), row.getString("decision"), row.getString("evidence_manifest_sha256"),
                    row.getString("decided_by"), row.getObject("decided_at", OffsetDateTime.class).toInstant(),
                    until == null ? null : until.toInstant(), row.getString("policy_revision"));
        }, tenant, scope.type(), scope.id(), policyRevision).stream().findFirst().orElse(null);
    }

    private String manifestDigest() {
        if (manifest == null || !Files.isRegularFile(manifest)) return null;
        try (var stream = Files.newInputStream(manifest)) {
            byte[] bytes = stream.readNBytes(MAX_MANIFEST_BYTES + 1);
            return bytes.length > 0 && bytes.length <= MAX_MANIFEST_BYTES
                    ? Digest.sha256(bytes)
                    : null;
        } catch (IOException unavailable) {
            return null;
        }
    }

    private void lock(String tenant, Scope scope) {
        String key = Json.canonical(List.of(tenant, scope.type(), scope.id(), policyRevision));
        db.query("select pg_advisory_xact_lock(hashtextextended(?,0))", row -> null, key);
    }

    private void audit(Actor actor, Decision decision, String reason) {
        db.update("""
                insert into app.release_authorization_audit(authorization_id,tenant_id,actor,
                    evidence_manifest_sha256,reason,trace_id) values (?,?,?,?,?,?) on conflict do nothing
                """, decision.id(), actor.tenantId(), actor.principalId(), decision.digest(), reason, TraceContextFilter.current());
    }
}
