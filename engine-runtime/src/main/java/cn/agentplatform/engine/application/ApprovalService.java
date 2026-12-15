package cn.agentplatform.engine.application;

import cn.agentplatform.common.*;
import cn.agentplatform.common.authority.HttpCurrentAuthorityClient.RetainedAuthorization;
import cn.agentplatform.engine.infra.DocumentWriteApprovals;
import cn.agentplatform.engine.infra.PortalRuntimeAccess.Grant;
import cn.agentplatform.engine.infra.TraceStore;
import cn.agentplatform.engine.infra.HighRiskApprovals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * Engine-owned approval authority; a builder role never implies permission to approve (§31.1.8).
 */
@Service
public class ApprovalService {
    private final TraceStore store;

    public ApprovalService(TraceStore store) {
        this.store = store;
    }

    private static final java.util.regex.Pattern CREDENTIAL = java.util.regex.Pattern.compile(
            "(?i)(?:password|passwd|passphrase|secret|token|api[-_]?key|authorization|cookie|private[-_]?key|auth[-_]?ref|credential)s?$");
    private static final java.util.regex.Pattern INLINE_CREDENTIAL = java.util.regex.Pattern.compile(
            "(?i)\\b(?:bearer|basic)\\s+\\S+|://[^/\\s]+@|[?&](?:[^&=]*(?:password|secret|token|api[-_]?key|signature|credential))=|-----BEGIN [^-]*PRIVATE KEY-----");

    private static JsonNode reviewSnapshot(JsonNode value) {
        if (value.isObject()) {
            var visible = Json.object();
            boolean namedCredential = CREDENTIAL.matcher(value.path("name").asText()).find();
            value.fields().forEachRemaining(field -> {
                String key = field.getKey();
                if (CREDENTIAL.matcher(key).find() || namedCredential && "value".equalsIgnoreCase(key))
                    visible.put(key, "〔已隐藏〕");
                else visible.set(key, reviewSnapshot(field.getValue()));
            });
            return visible;
        }
        if (value.isArray()) {
            var visible = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            value.forEach(item -> visible.add(reviewSnapshot(item)));
            return visible;
        }
        if (value.isTextual() && INLINE_CREDENTIAL.matcher(value.asText()).find())
            return com.fasterxml.jackson.databind.node.TextNode.valueOf("〔已隐藏〕");
        return value;
    }

    public List<Map<String, Object>> list(Actor actor) {
        return list(actor, appCode -> actor.roles());
    }

    public List<Map<String, Object>> documentWrites(String appCode, Actor reviewer, Grant grant) {
        requireDocumentReviewer(appCode, grant);
        var results = new ArrayList<Map<String, Object>>();
        for (var row : new DocumentWriteApprovals(store.db()).pending(appCode, reviewer)) {
            var snapshot = DocumentWriteApprovals.boundPending(row);
            var display = snapshot.deepCopy();
            display.set("args", TraceStore.json(row.get("args")));
            results.add(Map.ofEntries(
                    Map.entry("kind", "DOCUMENT_WRITE"), Map.entry("status", "PENDING"),
                    Map.entry("runId", row.get("public_id")), Map.entry("appCode", appCode),
                    Map.entry("nodeInstanceId", row.get("node_id")), Map.entry("nodeDefId", row.get("node_def_id")),
                    Map.entry("callId", row.get("call_id")), Map.entry("createdAt", row.get("created_at")),
                    Map.entry("expiresAt", snapshot.path("expiresAt").textValue()),
                    Map.entry("confirmRoles", snapshot.path("roles")),
                    Map.entry("snapshotDigest", row.get("snapshot_sha256")),
                    Map.entry("parameterSnapshot", reviewSnapshot(display))));
        }
        return results;
    }

    public Map<String, Object> decideDocumentWrite(String appCode, String publicId, long node, JsonNode request,
            Grant grant, RetainedAuthorization reviewer) {
        if (!request.isObject() || request.size() != 3 || !request.path("approved").isBoolean()
                || !request.path("requestId").isTextual() || !request.path("snapshotDigest").isTextual()
                || !request.path("snapshotDigest").asText().matches("[a-f0-9]{64}")
                || !request.path("requestId").asText().matches("[a-zA-Z0-9_-]{1,128}"))
            throw new PlatformException(400, "APPROVAL_INVALID", "确认需要有效的 requestId、snapshotDigest 与 approved");
        requireDocumentReviewer(appCode, grant);
        reviewer.requireVerified();
        var current = reviewer.current();
        return store.atomic(() -> {
            reviewer.requireVerified();
            var result = new DocumentWriteApprovals(store.db()).decide(appCode, publicId, node, request,
                    current.actor(), current.decisionId());
            reviewer.requireVerified();
            return result;
        });
    }

    private static void requireDocumentReviewer(String appCode, Grant grant) {
        if (grant == null || !grant.documentWrites().allows(appCode))
            throw new PlatformException(403, "APPROVAL_ROLE_REQUIRED", "当前审批人未获此应用的 APPROVER 授权");
    }

    public List<Map<String, Object>> list(Actor actor, java.util.function.Function<String, Set<String>> rolesForApp) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (var row :
                store.db()
                        .queryForList(
                                "select r.public_id as \"runId\",r.app_code as \"appCode\",n.id as"
                                    + " \"nodeInstanceId\",n.node_def_id as"
                                    + " \"nodeDefId\",n.definition,n.approval_context,n.started_at"
                                    + " as \"createdAt\",coalesce((n.approval_context->>'expiresAt')::timestamptz,n.started_at+make_interval(mins=>coalesce((n.definition->>'timeoutMin')::int,60)))"
                                    + " as \"expiresAt\",n.status,(select a.request_snapshot from"
                                    + " engine.attempt a where a.node_instance_id=n.id order by"
                                    + " a.attempt_no desc limit 1) as snapshot from"
                                    + " engine.node_instance n join engine.run r on r.id=n.run_id"
                                    + " where r.tenant_id=? and n.status='WAITING_APPROVAL'"
                                    + " and n.approval_context->>'kind' is distinct from 'DOCUMENT_WRITE' order"
                                    + " by n.id",
                                actor.tenantId())) {
            JsonNode definition = TraceStore.json(row.remove("definition")),
                    context = TraceStore.json(row.remove("approval_context"));
            JsonNode roles =
                    context.has("callId") ? context.path("roles") : definition.path("confirmRoles");
            if (!permitted(roles, rolesForApp.apply((String) row.get("appCode")))) continue;
            JsonNode snapshot =
                    context.has("callId") ? context : TraceStore.json(row.get("snapshot"));
            row.remove("snapshot");
            row.put("confirmRoles", roles);
            // 只对读投影脱敏。审批提交仍核对完整冻结快照摘要，不能让两个不同密值共享授权。
            row.put("parameterSnapshot", reviewSnapshot(snapshot));
            row.put("snapshotDigest", Digest.sha256(Json.canonical(snapshot)));
            if (context.has("callId")) row.put("callId", context.path("callId").asLong());
            if (context.has("actionPlanId")) {
                var plans = store.db().queryForList("select * from engine.action_plan where id=? and run_id=(select id from engine.run where public_id=? and tenant_id=?)",
                        context.path("actionPlanId").asLong(), row.get("runId"), actor.tenantId());
                if (!plans.isEmpty() && "HIGH".equals(plans.getFirst().get("risk"))) {
                    var plan = plans.getFirst();
                    boolean current = HighRiskApprovals.POLICY.equals(plan.get("approval_policy"));
                    var votes = current ? HighRiskApprovals.votes(plan, actor.tenantId()) : Json.tree(List.of());
                    row.put("approvalProgress", Map.of("policy", plan.get("approval_policy"), "required", 2,
                            "confirmedCount", votes.size(), "principals", votes.findValuesAsText("principalId"), "requiresReprepare", !current));
                }
            }
            result.add(row);
        }
        return result;
    }

    private boolean permitted(JsonNode roles, Actor actor) {
        return permitted(roles, actor.roles());
    }

    private boolean permitted(JsonNode roles, Set<String> effectiveRoles) {
        for (JsonNode role : roles) if (effectiveRoles.contains(role.asText())) return true;
        return false;
    }

    public Map<String, Object> approve(String publicId, long nid, JsonNode request, Actor actor) {
        if (request.path("requestId").asText().isBlank()
                || !request.path("approved").isBoolean()
                || request.path("snapshotDigest").asText().isBlank())
            throw new PlatformException(
                    400, "APPROVAL_INVALID", "确认需要requestId、snapshotDigest与approved");
        return store.atomic(
                () -> {
                    var runs =
                            store.db()
                                    .queryForList(
                                            "select * from engine.run where public_id=? and"
                                                    + " tenant_id=? for update",
                                            publicId,
                                            actor.tenantId());
                    if (runs.isEmpty()) throw new PlatformException(404, "RUN_NOT_FOUND", "确认不存在");
                    var run = runs.getFirst();
                    long rid = TraceStore.number(run, "id");
                    var rows =
                            store.db()
                                    .queryForList(
                                            "select * from engine.node_instance where id=? and"
                                                    + " run_id=? for update",
                                            nid,
                                            rid);
                    if (rows.isEmpty())
                        throw new PlatformException(404, "NODE_NOT_FOUND", "确认节点不存在");
                    var node = rows.getFirst();
                    JsonNode definition = TraceStore.json(node.get("definition")),
                            context = TraceStore.json(node.get("approval_context"));
                    if ("DOCUMENT_WRITE".equals(context.path("kind").asText()))
                        throw new PlatformException(403, "DOCUMENT_WRITE_REVIEW_ROUTE_REQUIRED", "文档写入须在对应应用的操作确认入口审核");
                    boolean tool = context.has("callId");
                    if (!permitted(
                            tool ? context.path("roles") : definition.path("confirmRoles"), actor))
                        throw new PlatformException(403, "APPROVAL_ROLE_REQUIRED", "当前角色无确认权限");
                    if ("FAILED".equals(node.get("status")) && "APPROVAL_TIMEOUT".equals(TraceStore.json(node.get("error")).path("semantic").asText()))
                        throw new PlatformException(409,"APPROVAL_EXPIRED","确认已过期");
                    if (!node.get("status").equals("WAITING_APPROVAL"))
                        return Map.of("runId", publicId, "deduped", true);
                    if (Set.of("CANCELLED", "FAILED", "SUCCEEDED").contains(run.get("status")))
                        throw new PlatformException(409, "RUN_TERMINAL", "运行已经结束");
                    boolean expired =
                            tool
                                    ? !Instant.parse(context.path("expiresAt").asText())
                                            .isAfter(Instant.now())
                                    : Boolean.TRUE.equals(
                                            store.db()
                                                    .queryForObject(
                                                            "select"
                                                                + " started_at+make_interval(mins=>coalesce((definition->>'timeoutMin')::int,60))<=now()"
                                                                + " from engine.node_instance where"
                                                                + " id=?",
                                                            Boolean.class,
                                                            nid));
                    if (expired) throw new PlatformException(409, "APPROVAL_EXPIRED", "确认已过期");
                    JsonNode snapshot =
                            tool
                                    ? context
                                    : Json.read(
                                            store.db()
                                                    .queryForObject(
                                                            "select request_snapshot::text from"
                                                                    + " engine.attempt where"
                                                                    + " node_instance_id=? order by"
                                                                    + " attempt_no desc limit 1",
                                                            String.class,
                                                            nid));
                    if (!Digest.sha256(Json.canonical(snapshot))
                            .equals(request.path("snapshotDigest").asText()))
                        throw new PlatformException(409, "APPROVAL_SNAPSHOT_CHANGED", "确认参数摘要不匹配");
                    boolean approved = request.path("approved").asBoolean();
                    // PLAT-15（契约 §14.5）：两段计划的审批门。先校验计划与审批节点一致，再校验高危
                    // 确认强度——任何拒绝都发生在任何状态写入之前，副作用不发生。plan 为 null 表示
                    // 旧一段审批（SINGLE_STEP / CONFIRM 节点），沿用既有语义。
                    Map<String, Object> plan = null;
                    if (context.has("actionPlanId")) {
                        var plans =
                                store.db()
                                        .queryForList(
                                                "select * from engine.action_plan where id=? for"
                                                    + " update",
                                                context.path("actionPlanId").asLong());
                        if (plans.isEmpty()
                                || !context
                                        .path("actionPlanDigest")
                                        .asText()
                                        .equals(plans.getFirst().get("digest")))
                            throw new PlatformException(
                                    409,
                                    "ACTION_PLAN_DIGEST_MISMATCH",
                                    "确认计划与审批节点不一致，请刷新确认列表后重试");
                        plan = plans.getFirst();
                        if (TraceStore.number(plan, "run_id") != rid || TraceStore.number(plan, "node_instance_id") != nid
                                || tool && TraceStore.number(plan, "call_id") != context.path("callId").asLong())
                            throw new PlatformException(409, "ACTION_PLAN_DIGEST_MISMATCH", "确认计划归属不一致");
                    }
                    if (plan != null && "HIGH".equals(plan.get("risk"))) {
                        if (request.path("requestId").asText().length() > 128)
                            throw new PlatformException(400, "APPROVAL_INVALID", "确认请求号过长");
                        request.fieldNames().forEachRemaining(key -> {
                            if (!Set.of("requestId", "approved", "snapshotDigest", "doubleConfirmed").contains(key))
                                throw new PlatformException(400, "APPROVAL_INVALID", "高危审批不得自报确认人、票据或审批材料");
                        });
                        Actor voter = HighRiskApprovals.verifiedVoter(actor);
                        if (approved) {
                            HighRiskApprovals.requirePolicy(plan);
                            var votes = (com.fasterxml.jackson.databind.node.ArrayNode) HighRiskApprovals.votes(plan, actor.tenantId()).deepCopy();
                            boolean existingVoter = false;
                            for (var vote : votes) if (voter.principalId().equals(vote.path("principalId").asText())) existingVoter = true;
                            if (existingVoter)
                                return Map.of("runId", publicId, "status", "WAITING_APPROVAL", "approvalCount", votes.size(), "requiredApprovals", 2, "deduped", true);
                            votes.add(Json.tree(Map.of("tenantId", voter.tenantId(), "principalId", voter.principalId(),
                                    "approved", true, "planDigest", plan.get("digest"), "requestId", request.path("requestId").asText(),
                                    "approvedAt", Instant.now().toString())));
                            // 审批事实只由当前已验请求身份产生；原行锁与 JSON 版本 CAS 一起避免重复计人。
                            int recorded = store.db().update("update engine.action_plan set approvals=?::jsonb where id=? and digest=? and approvals=?::jsonb and status='PREPARED'",
                                    Json.write(votes), plan.get("id"), plan.get("digest"), Json.write(TraceStore.json(plan.get("approvals"))));
                            if (recorded != 1) throw new PlatformException(409, "APPROVAL_SNAPSHOT_CHANGED", "审批事实已变化，请刷新后重试");
                            plan.put("approvals", votes);
                            if (votes.size() < 2) {
                                store.event(rid, "APPROVAL_RECORDED", Map.of("nodeInstanceId", nid, "actionPlanId", plan.get("id"),
                                        "approvedBy", voter.principalId(), "requestId", request.path("requestId").asText(), "approvalCount", votes.size(), "requiredApprovals", 2));
                                return Map.of("runId", publicId, "status", "WAITING_APPROVAL", "approvalCount", votes.size(), "requiredApprovals", 2);
                            }
                        }
                    }
                    if (tool) {
                        ObjectNode decision = (ObjectNode) context.deepCopy();
                        decision.put("status", approved ? "APPROVED" : "REJECTED");
                        decision.put("approvedBy", actor.principalId());
                        decision.put("approvedAt", Instant.now().toString());
                        decision.put("requestId", request.path("requestId").asText());
                        int changed =
                                store.db()
                                        .update(
                                                "update engine.tool_call set"
                                                    + " approval_context=?::jsonb,status=case when"
                                                    + " ? then status else 'FAILED'"
                                                    + " end,error_semantic=case when ? then"
                                                    + " error_semantic else 'NO_PERMISSION' end"
                                                    + " where id=? and run_id=? and"
                                                    + " node_instance_id=? and skill_version_id=?"
                                                    + " and args_digest=? and status='REGISTERED'",
                                                Json.write(decision),
                                                approved,
                                                approved,
                                                context.path("callId").asLong(),
                                                rid,
                                                nid,
                                                context.path("skillVersionId").asLong(),
                                                context.path("parametersDigest").asText());
                        if (changed != 1)
                            throw new PlatformException(
                                    409, "APPROVAL_CALL_CHANGED", "确认调用版本或参数发生变化");
                    }
                    // Approval only requeues work. The new owner still performs the standard
                    // logical-result
                    // CAS.
                    store.db()
                            .update(
                                    "update engine.node_instance set"
                                            + " status=?,released=true,error=?::jsonb,ended_at=case"
                                            + " when ? then null else now() end where id=?",
                                    approved ? "READY" : "FAILED",
                                    approved
                                            ? null
                                            : Json.write(
                                                    Map.of(
                                                            "semantic",
                                                            "APPROVAL_REJECTED",
                                                            "message",
                                                            "确认人拒绝")),
                                    approved,
                                    nid);
                    Map<String, Object> event = new LinkedHashMap<>();
                    event.put("nodeInstanceId", nid);
                    event.put("approved", approved);
                    event.put("requestId", request.path("requestId").asText());
                    event.put("approvedBy", actor.principalId());
                    if (tool) event.put("callId", context.path("callId").asLong());
                    // PLAT-15 审计：confirmBy/confirmAt 落计划行，actionPlanId/risk 随 APPROVAL_DONE
                    // 事件进运行事件流（方案 §4.15 第5项 runId/actionPlanId/confirmBy/confirmAt/result）。
                    if (plan != null) {
                        store.db()
                                .update(
                                        "update engine.action_plan set status=?,confirmed_by=?,confirmed_at=now(),double_confirmed=?"
                                            + " where id=?",
                                        approved ? "APPROVED" : "REJECTED",
                                        actor.principalId(),
                                        !"HIGH".equals(plan.get("risk")) && request.path("doubleConfirmed").asBoolean(false),
                                        plan.get("id"));
                        event.put("actionPlanId", TraceStore.number(plan, "id"));
                        event.put("risk", plan.get("risk"));
                        if ("HIGH".equals(plan.get("risk"))) {
                            event.put("approvalPolicy", plan.get("approval_policy"));
                            event.put("approvalCount", TraceStore.json(plan.get("approvals")).size());
                        }
                    }
                    store.event(rid, "APPROVAL_DONE", event);
                    store.db()
                            .update(
                                    "update engine.run set status='RUNNING',dispatch_next_at=now()"
                                            + " where id=? and status='WAITING_APPROVAL'",
                                    rid);
                    return Map.of("runId", publicId, "status", "RUNNING");
                });
    }

    // The same predicate is re-evaluated under the run/node locks. A refreshed or approved
    // request cannot expire on the basis of the preceding unlocked scan.
    private static final String EXPIRING = """
        n.approval_context->>'kind' is distinct from 'DOCUMENT_WRITE' and
        ((n.status='WAITING_APPROVAL' and r.status not in ('SUCCEEDED','FAILED','CANCELLED')
          and coalesce((n.approval_context->>'expiresAt')::timestamptz,
              n.started_at+make_interval(mins=>coalesce((n.definition->>'timeoutMin')::int,60)))<=clock_timestamp())
         or (n.status='FAILED' and n.error->>'semantic'='APPROVAL_TIMEOUT'
          and not exists(select 1 from engine.run_authority a where a.run_id=r.id)
          and exists(select 1 from engine.tool_call c where c.run_id=r.id and c.node_instance_id=n.id
              and c.id::text=n.approval_context->>'callId' and c.status='REGISTERED' and c.claimed_at is null)
          and exists(select 1 from engine.run_event e where e.run_id=r.id and e.type='APPROVAL_DONE'
              and e.payload->>'nodeInstanceId'=n.id::text and e.payload->>'reason'='APPROVAL_TIMEOUT' and e.payload->'approved'='false'::jsonb)))
        """;

    @Scheduled(fixedDelay = 60000)
    public void expire() {
        var candidates=store.db().queryForList("select n.id,n.run_id from engine.node_instance n join engine.run r on r.id=n.run_id where "+EXPIRING);
        for (var candidate:candidates) store.atomic(()->{
            long rid=TraceStore.number(candidate,"run_id"),nid=TraceStore.number(candidate,"id");
            store.lockRun(rid);
            var locked=store.db().queryForList("select n.status,n.approval_context from engine.node_instance n join engine.run r on r.id=n.run_id where n.id=? and r.id=? and "
                    +EXPIRING+" for update of n",nid,rid);
            if (locked.isEmpty()) return null;
            var node=locked.getFirst();
            boolean fresh="WAITING_APPROVAL".equals(node.get("status"));
            if (TraceStore.json(node.get("approval_context")).has("callId")) {
                if (store.protectedRun(rid)) {
                    // Existing protected waits still expire. Never inspect or repair their separate execution ledger here.
                    if (!fresh) return null;
                } else if (closeExpiredCall(rid,nid)!=1) return null;
            }
            if (fresh) {
                store.db().update("""
                        update engine.node_instance set status='FAILED',ended_at=now(),error='{"semantic":"APPROVAL_TIMEOUT","message":"确认超时"}'
                        where id=? and status='WAITING_APPROVAL'
                        """,nid);
                store.event(rid,"APPROVAL_DONE",Map.of("nodeInstanceId",nid,"approved",false,"reason","APPROVAL_TIMEOUT"));
            }
            store.db().update("update engine.run set status='RUNNING',dispatch_next_at=now() where id=? and status='WAITING_APPROVAL'",rid);
            return null;
        });
    }

    // Retire only the frozen, still-pending call and an ungranted plan of that exact call.
    // Rejection here carries no human signature. The timeout event and call carry the reason.
    private int closeExpiredCall(long rid,long nid) {
        return store.db().update("""
            with pending as materialized (
                select c.id,p.id as plan_id from engine.node_instance n
                join engine.tool_call c on (c.run_id,c.node_instance_id)=(n.run_id,n.id)
                left join engine.action_plan p on (p.run_id,p.node_instance_id,p.call_id)=(n.run_id,n.id,c.id)
                    and p.id::text=n.approval_context->>'actionPlanId' and p.digest=n.approval_context->>'actionPlanDigest'
                where n.run_id=? and n.id=? and c.id::text=n.approval_context->>'callId'
                    and c.skill_version_id::text=n.approval_context->>'skillVersionId' and c.args_digest=n.approval_context->>'parametersDigest'
                    and c.approval_context=n.approval_context and c.approval_context->>'status'='PENDING'
                    and (c.approval_context->>'expiresAt')::timestamptz<=clock_timestamp()
                    and c.status='REGISTERED' and c.claimed_at is null and c.claimed_by is null and c.claimed_lease is null
                    and c.result is null and c.result_ref is null
                    and (not jsonb_exists(n.approval_context,'actionPlanId') or (p.status='PREPARED' and p.execute_granted_at is null
                        and p.result_digest is null and p.executed_status is null and p.expires_at<=clock_timestamp())) for update of c
            ), retired as (
                update engine.action_plan p set status='REJECTED' from pending m
                where p.id=m.plan_id and p.status='PREPARED' and p.execute_granted_at is null and p.result_digest is null and p.executed_status is null returning p.id
            )
            update engine.tool_call c set status='FAILED',error_semantic='APPROVAL_TIMEOUT',
                approval_context=c.approval_context || '{"status":"EXPIRED","reason":"APPROVAL_TIMEOUT"}'::jsonb
            from pending m where c.id=m.id and (m.plan_id is null or exists(select 1 from retired p where p.id=m.plan_id))
            """,rid,nid);
    }
}
