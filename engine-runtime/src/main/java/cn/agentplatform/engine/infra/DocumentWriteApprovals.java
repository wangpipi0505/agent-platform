package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.DocumentToolkitOperations;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.DocumentToolkitInvocation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** A portal reviewer can record a decision, while the authorized run worker owns its application. */
public final class DocumentWriteApprovals {
    static final String KIND = "DOCUMENT_WRITE";
    static final String ROLE = "APPROVER";

    static final String READY = """
            exists(select 1 from engine.document_write_approval p
              join engine.node_instance waiting on waiting.id=p.node_id and waiting.run_id=p.run_id
              where p.run_id=r.id and waiting.status='WAITING_APPROVAL' and p.consumed_at is null
                and (p.decision is not null or p.expires_at<=clock_timestamp()))
            """;

    private static final String PROJECTION = """
            select p.*,r.public_id,r.app_code,r.principal_id,r.status as run_status,
              n.node_def_id,n.status as node_status,n.approval_context as node_context,
              a.status as waiting_status,a.checkpoint as snapshot,a.ended_at as created_at,
              c.skill_code,c.skill_version_id,c.skill_contract_sha256,c.args_digest,c.args,
              c.status as call_status,c.attempt_id,c.approval_context as call_context,
              p.expires_at>clock_timestamp() as live
            from engine.document_write_approval p
            join engine.run r on r.id=p.run_id
            join engine.node_instance n on n.id=p.node_id and n.run_id=r.id
            join engine.attempt a on a.id=p.waiting_attempt_id and a.node_instance_id=n.id
            join engine.tool_call c on c.id=p.call_id and c.run_id=r.id and c.node_instance_id=n.id
            """;

    private final JdbcTemplate db;

    public DocumentWriteApprovals(JdbcTemplate db) {
        this.db = db;
    }

    static boolean isWrite(Object code) {
        return DocumentToolkitOperations.writes(code);
    }

    static ObjectNode freeze(Map<String, Object> call, JsonNode offer, Instant expiry) {
        var args = TraceStore.json(call.get("arguments"));
        var roles = offer.path("roles");
        String hash = Digest.sha256(Json.canonical(args));
        String intent = offer.path("businessIntentInput").asText("");
        if (!isWrite(call.get("skillCode"))
                || !offer.isObject() || offer.has("actionPlan") || !roles.isArray()
                || java.util.stream.StreamSupport.stream(roles.spliterator(), false)
                        .noneMatch(role -> ROLE.equals(role.textValue()))
                || !"SINGLE_STEP".equals(offer.path("approvalMode").asText())
                || !"STANDARD".equals(offer.path("risk").asText())
                || !Objects.equals(call.get("skillContractSha256"), offer.path("skillContractSha256").textValue())
                || !intent.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")
                || !args.path(intent).isTextual() || !args.path(intent).textValue().matches("[A-Za-z0-9._:-]{1,128}")
                || TraceStore.number(call, "callId") != offer.path("callId").asLong()
                || TraceStore.number(call, "skillVersionId") != offer.path("skillVersionId").asLong()
                || !args.isObject() || !hash.equals(call.get("argsDigest"))
                || !hash.equals(offer.path("parametersDigest").asText())
                || !Json.canonical(args).equals(Json.canonical(offer.path("args"))))
            throw changed();

        var snapshot = Json.object();
        snapshot.put("kind", KIND);
        snapshot.put("runId", call.get("runId").toString());
        snapshot.put("nodeInstanceId", TraceStore.number(call, "nodeInstanceId"));
        snapshot.put("waitingAttemptId", TraceStore.number(call, "attemptId"));
        snapshot.put("callId", TraceStore.number(call, "callId"));
        snapshot.put("skillCode", call.get("skillCode").toString());
        snapshot.put("skillVersionId", TraceStore.number(call, "skillVersionId"));
        snapshot.put("skillContractSha256", call.get("skillContractSha256").toString());
        snapshot.put("parametersDigest", hash);
        snapshot.put("businessIntentInput", intent);
        snapshot.put("expiresAt", expiry.toString());
        snapshot.set("roles", Json.tree(List.of(ROLE)));
        return snapshot;
    }

    static String digest(JsonNode snapshot) {
        return Digest.sha256(Json.canonical(snapshot));
    }

    void open(long run, long call, long node, long attempt, JsonNode snapshot, Instant deadline) {
        db.update("""
                insert into engine.document_write_approval
                  (call_id,run_id,node_id,waiting_attempt_id,snapshot_sha256,expires_at)
                values(?,?,?,?,?,?)
                """, call, run, node, attempt, digest(snapshot), Timestamp.from(deadline));
    }

    public List<Map<String, Object>> pending(String appCode, Actor reviewer) {
        return db.queryForList(PROJECTION + """
                where r.tenant_id=? and r.app_code=? and r.principal_id<>?
                  and r.status in ('RUNNING','WAITING_APPROVAL') and n.status='WAITING_APPROVAL'
                  and p.consumed_at is null and p.decision is null and p.expires_at>clock_timestamp()
                order by p.expires_at,p.node_id
                """, reviewer.tenantId(), appCode, reviewer.principalId());
    }

    Map<String, Object> find(long run, long node) {
        return db.queryForList(PROJECTION + " where p.run_id=? and p.node_id=?", run, node)
                .stream().findFirst().orElse(null);
    }

    List<Map<String, Object>> ready(long run) {
        return db.queryForList(PROJECTION + """
                where p.run_id=? and n.status='WAITING_APPROVAL' and p.consumed_at is null
                  and (p.decision is not null or p.expires_at<=clock_timestamp())
                order by p.node_id
                """, run);
    }

    public static ObjectNode boundPending(Map<String, Object> row) {
        var snapshot = bound(row);
        var pending = snapshot.deepCopy().put("status", "PENDING");
        if (!"WAITING_APPROVAL".equals(row.get("waiting_status"))
                || !"WAITING_APPROVAL".equals(row.get("node_status"))
                || !"REGISTERED".equals(row.get("call_status"))
                || TraceStore.number(row, "attempt_id") != TraceStore.number(row, "waiting_attempt_id")
                || !pending.equals(TraceStore.json(row.get("node_context")))
                || !pending.equals(TraceStore.json(row.get("call_context"))))
            throw changed();
        return snapshot;
    }

    private static ObjectNode bound(Map<String, Object> row) {
        var snapshot = TraceStore.json(row.get("snapshot"));
        var args = TraceStore.json(row.get("args"));
        boolean originalDocx = !snapshot.has("skillCode") && DocumentToolkitInvocation.DOCX_WRITE.equals(row.get("skill_code"));
        if (!(snapshot instanceof ObjectNode object)
                || !KIND.equals(snapshot.path("kind").asText()) || !isWrite(row.get("skill_code"))
                || (!originalDocx && !Objects.equals(row.get("skill_code"), snapshot.path("skillCode").textValue()))
                || !Objects.equals(row.get("public_id"), snapshot.path("runId").asText())
                || !Objects.equals(row.get("snapshot_sha256"), digest(snapshot))
                || !numberMatches(row, "node_id", snapshot, "nodeInstanceId")
                || !numberMatches(row, "call_id", snapshot, "callId")
                || !numberMatches(row, "waiting_attempt_id", snapshot, "waitingAttemptId")
                || !numberMatches(row, "skill_version_id", snapshot, "skillVersionId")
                || !Objects.equals(row.get("skill_contract_sha256"), snapshot.path("skillContractSha256").asText())
                || !Objects.equals(row.get("args_digest"), snapshot.path("parametersDigest").asText())
                || !Objects.equals(row.get("args_digest"), digest(args))
                || !snapshot.path("actionPlanId").isIntegralNumber() || snapshot.path("actionPlanId").asLong() < 1
                || !snapshot.path("actionPlanDigest").asText().matches("[a-f0-9]{64}")
                || !((Timestamp) row.get("expires_at")).toInstant().toString().equals(snapshot.path("expiresAt").asText())
                || !Json.tree(List.of(ROLE)).equals(snapshot.path("roles")))
            throw changed();
        return object;
    }

    private static boolean numberMatches(Map<String, Object> row, String column, JsonNode snapshot, String field) {
        return TraceStore.number(row, column) == snapshot.path(field).asLong();
    }

    public Map<String, Object> decide(String appCode, String publicId, long node, JsonNode request,
            Actor reviewer, String authorityDecisionId) {
        var runs = db.queryForList("""
                select id,principal_id,status from engine.run where public_id=? and tenant_id=? and app_code=? for update
                """, publicId, reviewer.tenantId(), appCode);
        if (runs.isEmpty()) throw unavailable();
        var run = runs.getFirst();
        if (reviewer.principalId().equals(run.get("principal_id")))
            throw new PlatformException(403, "DOCUMENT_WRITE_SELF_APPROVAL_DENIED", "发起人不能审核本次文档写入");
        var row = find(TraceStore.number(run, "id"), node);
        if (row == null) throw unavailable();
        if (!Objects.equals(row.get("snapshot_sha256"), request.path("snapshotDigest").asText()))
            throw changed();

        boolean approved = request.path("approved").booleanValue();
        String decision = approved ? "APPROVED" : "REJECTED";
        String requestId = request.path("requestId").textValue();
        var result = new LinkedHashMap<String, Object>(Map.of("runId", publicId, "nodeInstanceId", node,
                "status", "DECISION_RECORDED", "approved", approved));
        if (row.get("decision") != null) {
            if (!decision.equals(row.get("decision")) || !requestId.equals(row.get("request_id"))
                    || !reviewer.principalId().equals(row.get("reviewed_by")))
                throw new PlatformException(409, "DOCUMENT_WRITE_DECISION_EXISTS", "该文档写入已被审核");
            result.put("deduped", true);
            return result;
        }

        if (!Boolean.TRUE.equals(row.get("live"))) throw expired();
        if (!Set.of("RUNNING", "WAITING_APPROVAL").contains(run.get("status"))) throw unavailable();
        boundPending(row);
        if (db.update("""
                with checked as (select clock_timestamp() as reviewed_at)
                update engine.document_write_approval p
                set decision=?,reviewed_by=?,reviewed_at=checked.reviewed_at,request_id=?,reviewer_decision_id=?
                from checked
                where call_id=? and snapshot_sha256=? and consumed_at is null
                  and decision is null and expires_at>checked.reviewed_at
                """, decision, reviewer.principalId(), requestId, authorityDecisionId,
                row.get("call_id"), row.get("snapshot_sha256")) != 1) throw expired();
        return result;
    }

    void consume(long call) {
        if (db.update("""
                update engine.document_write_approval set consumed_at=clock_timestamp()
                where call_id=? and consumed_at is null
                """, call) != 1) throw changed();
    }

    boolean permits(Map<String, Object> call) {
        long run = TraceStore.number(call, "run_id");
        var row = find(run, TraceStore.number(call, "node_instance_id"));
        if (row == null || row.get("consumed_at") == null || !"APPROVED".equals(row.get("decision"))
                || !Boolean.TRUE.equals(row.get("live")) || !row.get("call_id").equals(call.get("id"))
                || Objects.equals(row.get("reviewed_by"), row.get("principal_id"))
                || !row.get("attempt_id").equals(call.get("attempt_id"))
                || row.get("waiting_attempt_id").equals(row.get("attempt_id"))) return false;
        try {
            var snapshot = bound(row);
            if (!appliedContext(snapshot, row, "APPROVED").equals(TraceStore.json(call.get("approval_context")))) return false;
            return Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select 1 from engine.action_plan
                      where id=? and run_id=? and call_id=? and node_instance_id=? and digest=?
                        and status='APPROVED' and expires_at>clock_timestamp() and risk='STANDARD'
                        and business_key is not null and business_payload_sha=?)
                    """, Boolean.class, snapshot.path("actionPlanId").asLong(), run, row.get("call_id"),
                    row.get("node_id"), snapshot.path("actionPlanDigest").textValue(), row.get("args_digest")));
        } catch (PlatformException invalid) {
            return false;
        }
    }

    static ObjectNode appliedContext(ObjectNode snapshot, Map<String, Object> row, String status) {
        var result = snapshot.deepCopy().put("status", status);
        if (row.get("reviewed_by") != null) {
            result.put("approvedBy", row.get("reviewed_by").toString());
            result.put("approvedAt", ((Timestamp) row.get("reviewed_at")).toInstant().toString());
            result.put("requestId", row.get("request_id").toString());
            result.put("reviewerDecisionId", row.get("reviewer_decision_id").toString());
        }
        return result;
    }

    static PlatformException changed() {
        return new PlatformException(409, "APPROVAL_SNAPSHOT_CHANGED", "文档写入确认快照或调用不匹配");
    }

    private static PlatformException unavailable() {
        return new PlatformException(404, "DOCUMENT_WRITE_APPROVAL_NOT_FOUND", "文档写入确认不存在");
    }

    private static PlatformException expired() {
        return new PlatformException(409, "APPROVAL_EXPIRED", "文档写入确认已过期");
    }
}
