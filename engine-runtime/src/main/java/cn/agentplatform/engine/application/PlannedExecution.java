package cn.agentplatform.engine.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.engine.domain.InitialChatRules;
import cn.agentplatform.engine.infra.TraceStore;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A submitted plan retains the owner's app-version authority for each real run at admission. */
@Service
public class PlannedExecution {
    private final TraceStore store;
    private final RunService runs;
    private final PlanConditions conditions;
    private final TaskDispatcher dispatcher;
    private final String owner = "plan-" + UUID.randomUUID();

    public PlannedExecution(TraceStore store, RunService runs, TaskDispatcher dispatcher, PlanConditions conditions) {
        this.store = store;
        this.runs = runs;
        this.conditions = conditions;
        this.dispatcher = dispatcher;
    }

    /** Retained IAM proof is obtained outside the task transaction, separately for every run. */
    @Scheduled(fixedDelayString = "${agent.task.dispatch.cleanup-millis:2000}")
    public void reconcileSkippedRuns() {
        var candidates = store.db().queryForList("""
                select t.id as task,s.run_id,exists(select 1 from engine.run_authority a where a.run_id=r.id) as protected
                from engine.task t join engine.task_step s on s.task_id=t.id join engine.run r on r.id=s.run_id
                left join engine.run_authority a on a.run_id=r.id
                where t.role='PLANNED_EXEC' and s.state in ('SKIPPED','CANCELLED','FAILED')
                  and r.status in ('PENDING','RUNNING') and (a.blocked_reason is null or a.blocked_reason='AUTHORITY_UNAVAILABLE')
                  and (a.retry_not_before is null or a.retry_not_before<=now())
                order by a.last_checked_at nulls first,r.id limit 32
                """);
        for (var row : candidates) {
            long task = TraceStore.number(row, "task");
            long run = TraceStore.number(row, "run_id");
            try {
                if (Boolean.TRUE.equals(row.get("protected"))) {
                    runs.cancelSkippedPlanRun(task, run);
                } else {
                    store.cancelSkippedPlanRun(task, run, null);
                }
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(PlannedExecution.class).warn(
                        "Plan run cleanup retry taskId={} runId={} cause={}", task, run,
                        failure instanceof PlatformException typed ? typed.code() : failure.getClass().getSimpleName());
            }
        }
    }

    public void prepare(String app, String child, Actor actor) {
        var tasks = store.db().queryForList("""
                select * from engine.task where public_id=? and app_code=? and tenant_id=? and principal_id=?
                and role='PLANNED_EXEC' and purpose='EXECUTE'
                """, child, app, actor.tenantId(), actor.principalId());
        if (tasks.isEmpty()) throw new PlatformException(404, "TASK_NOT_FOUND", "执行任务不存在");
        var task = tasks.getFirst();
        if (!"ACCEPTED".equals(task.get("state"))) return;
        long id = TraceStore.number(task, "id");
        var steps = store.db().queryForList("""
                select s.step_id,p.kind,p.target_ref,p.input_bindings,p.depends_on,s.run_id
                from engine.task_step s join engine.plan_step p on p.step_id=s.step_id and p.plan_revision_id=?
                where s.task_id=? order by s.step_id
                """, task.get("selected_plan_revision_id"), id);
        String currentStep = null;
        try {
            if (steps.isEmpty()) throw new PlatformException(409, "PLAN_STEPS_MISSING", "修订没有执行步骤");
            for (var step : steps) {
                if (step.get("run_id") != null) continue;
                String stepId = step.get("step_id").toString();
                currentStep = stepId;
                String kind = step.get("kind").toString();
                if ("CONDITION".equals(kind)) {
                    conditions.prepare(task, step, actor);
                    continue;
                }
                if ("SKILL".equals(kind)) {
                    var inputs = TraceStore.json(step.get("input_bindings"));
                    String target = step.get("target_ref").toString();
                    if (task.get("tool_policy") != null) {
                        var allowed = Tasks.allowedTaskTools(TraceStore.json(task.get("tool_policy")));
                        if (!permitsSkill(allowed, target))
                            throw new PlatformException(403, "TASK_TOOL_DENIED", "任务工具策略不允许该技能");
                    }
                    try {
                        runs.createForPlanSkill(app, inputs, actor, target, run ->
                                attach(task, stepId, kind, target, inputs, run));
                    } catch (DuplicateAdmission raced) {
                        // A concurrent replay committed the winning run in the same task transaction.
                    }
                    continue;
                }
                if (!Set.of("MODEL", "AGENT", "FLOW").contains(kind))
                    throw new PlatformException(409, "PLAN_STEP_UNSUPPORTED", "当前执行器不能执行该步骤类型");
                var bindings = TraceStore.json(step.get("input_bindings"));
                var inputs = bindings.isEmpty() && !"FLOW".equals(kind) ? Json.tree(Map.of("message", task.get("goal"))) : bindings;
                if (!"FLOW".equals(kind) && (inputs.size() != 1 || !inputs.path("message").isTextual()))
                    throw new PlatformException(409, "PLAN_BINDING_UNSUPPORTED", "模型步骤需要文本 message 绑定");
                try {
                    var tools = "MODEL".equals(kind) ? Set.<String>of()
                            : task.get("tool_policy") == null ? null : Tasks.allowedTaskTools(TraceStore.json(task.get("tool_policy")));
                    runs.createForPlan(app, inputs, tools, actor, "FLOW".equals(kind), runId ->
                            attach(task, stepId, kind, step.get("target_ref").toString(), inputs, runId));
                } catch (DuplicateAdmission raced) {
                    // A simultaneous request already attached this step or settled the task.
                }
            }
            store.db().update("""
                    update engine.task t set state='QUEUED',state_version=state_version+1,updated_at=now()
                    where t.id=? and t.state='ACCEPTED' and not exists
                    (select 1 from engine.task_step where task_id=t.id and run_id is null)
                    """, id);
        } catch (PlatformException failure) {
            if (failure.status() >= 500) throw failure;
            String stepId = currentStep;
            store.atomic(() -> {
                if ("ACCEPTED".equals(lock(id))) fail(id, stepId, failure.code());
                return null;
            });
        }
    }

    static boolean permitsSkill(Set<String> allowed, String target) {
        if (allowed == null) return true;
        if (!target.startsWith("skill:")) return false;
        String code = target.substring("skill:".length()).split("@", 2)[0];
        // An explicit versioned reference must match in full. Older task policies may list a bare skill code.
        return allowed.contains(target) || allowed.contains(code);
    }

    private void attach(Map<String, Object> task, String step, String kind, String target, JsonNode inputs, long runId) {
        long id = TraceStore.number(task, "id");
        if (!"ACCEPTED".equals(lock(id))) throw new DuplicateAdmission();
        var run = store.db().queryForMap("""
                select r.snapshot,r.app_version_id from engine.run r where r.id=? and r.app_code=?
                and r.tenant_id=? and r.principal_id=?
                """, runId, task.get("app_code"), task.get("tenant_id"), task.get("principal_id"));
        var snapshot = TraceStore.json(run.get("snapshot"));
        if (!task.get("config_release_id").equals("appver-" + run.get("app_version_id"))
                || !task.get("config_digest").equals(snapshot.path("candidateSha256").asText()))
            throw new PlatformException(409, "APP_PUBLICATION_CHANGED", "计划固定的发布版本已变化");
        verifyTarget(snapshot, kind, target, task.get("app_code").toString());
        int attached = store.db().update("""
                update engine.task_step set run_id=?,resolved_input_digest=? where task_id=? and step_id=? and run_id is null
                """, runId, Digest.sha256(Json.canonical(inputs)), id, step);
        if (attached != 1) throw new DuplicateAdmission();
        store.db().update("update engine.task_dispatch set run_id=? where task_id=? and step_id=?", runId, id, step);
    }

    static void verifyTarget(JsonNode snapshot, String kind, String target, String app) {
        if ("SKILL".equals(kind)) {
            cn.agentplatform.engine.domain.PlanSkill.pin(snapshot, target);
            if (!target.equals(snapshot.path("planSkillTarget").asText())) throw cn.agentplatform.engine.infra.RunAuthorityStore.denied();
            return;
        }
        if ("AGENT".equals(kind)) {
            int version = snapshot.path("versionNo").asInt();
            if (!target.equals("agent:" + app) && !(version > 0 && target.equals("agent:" + app + "@" + version)))
                throw new PlatformException(409, "PLAN_AGENT_MISMATCH", "步骤目标不在固定的智能体发布版本内");
            return;
        }
        if ("FLOW".equals(kind)) {
            String flow = snapshot.path("config").path("flowRef").asText("");
            if (!target.equals("flow:" + app) && !(target.equals(flow) || target.equals("flow:" + flow)))
                throw new PlatformException(409, "PLAN_FLOW_MISMATCH", "步骤目标不在固定的流程发布版本内");
            return;
        }
        long entry = InitialChatRules.entryId(snapshot);
        FrozenModels.reference(snapshot, entry);
        boolean matched = false;
        for (var model : snapshot.path("dependencyVersions").path("modelRefs")) {
            if (model.path("modelEntryId").asLong() == entry)
                matched = target.equals("model:" + model.path("entry").path("modelName").asText())
                        || target.equals("model:" + entry);
        }
        if (!matched) throw new PlatformException(409, "PLAN_MODEL_MISMATCH", "步骤目标与发布模型不符");
    }

    /** The losing run and its retained authorization roll back together. */
    private static final class DuplicateAdmission extends RuntimeException {}

    @Scheduled(fixedDelayString = "${agent.task.dispatch.poll-millis:500}")
    public void poll() {
        var tasks = store.db().queryForList("""
                select id from engine.task t where role='PLANNED_EXEC' and
                (state in ('QUEUED','RUNNING') or (state='CANCELLED' and not exists
                    (select 1 from engine.subtask_receipt where child_task_id=t.id)) or (state='ACCEPTED' and updated_at<now()-interval '5 minutes'
                   and exists(select 1 from engine.task_step where task_id=t.id)))
                order by updated_at,id limit 32
                """, Long.class);
        for (long id : tasks) {
            try {
                store.atomic(() -> { advance(id); return null; });
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(PlannedExecution.class)
                        .warn("Plan dispatch retry taskId={} cause={}", id, failure instanceof PlatformException typed ? typed.code() : failure.getClass().getSimpleName());
            }
        }
    }

    private String lock(long id) {
        return store.db().queryForObject("select state from engine.task where id=? for update", String.class, id);
    }

    private void advance(long id) {
        String state = lock(id);
        if ("CANCELLED".equals(state)) {
            if (store.db().queryForObject("select count(*) from engine.subtask_receipt where child_task_id=?", Integer.class, id) == 0)
                fail(id, null, "USER_CANCEL");
            return;
        }
        if ("ACCEPTED".equals(state)) { fail(id, null, "PLAN_PREPARATION_EXPIRED"); return; }
        if (!Set.of("QUEUED", "RUNNING").contains(state)) return;
        store.db().update("update engine.task set state='RUNNING',state_version=state_version+1,updated_at=now() where id=? and state='QUEUED'", id);
        var steps = store.db().queryForList("""
                select s.step_id,s.state,d.lease_owner,d.lease_until>now() as live,d.generation,r.status,
                       r.public_id,r.output,r.stop_reason,r.id as run_id,r.trigger_type,
                       case when a.blocked_reason in ('AUTHORITY_DENIED','AUTHORITY_EXPIRED')
                         and (r.dispatch_until is null or r.dispatch_until<=now())
                         and not exists(select 1 from engine.node_instance n where n.run_id=r.id and n.lease_until>now())
                         then a.blocked_reason end as terminal_denial
                from engine.task_step s join engine.task_dispatch d using(task_id,step_id)
                join engine.run r on r.id=s.run_id left join engine.run_authority a on a.run_id=r.id
                where s.task_id=? and s.state in ('READY','RUNNING')
                order by s.step_id
                """, id);
        for (var step : steps) {
            String stepId = step.get("step_id").toString();
            if (step.get("terminal_denial") != null) {
                fail(id, stepId, step.get("terminal_denial").toString());
                return;
            }
            if (!owner.equals(step.get("lease_owner")) || !Boolean.TRUE.equals(step.get("live"))) {
                var claim = dispatcher.claim(id, stepId, owner, 30);
                if (claim == null) continue;
                step.put("generation", claim.get("generation"));
            }
            if ("PLAN_LOCAL".equals(step.get("trigger_type")) && "PENDING".equals(step.get("status"))) {
                boolean value = conditions.evaluate(id, stepId, TraceStore.number(step, "run_id"));
                step.put("output", Json.write(Map.of("conditionResult", value)));
                step.put("status", "SUCCEEDED");
                if (!value) {
                    skipCondition(id, stepId, step);
                    continue;
                }
            }
            switch (step.get("status").toString()) {
                case "SUCCEEDED" -> {
                    String digest = Digest.sha256(Json.canonical(TraceStore.json(step.get("output"))));
                    dispatcher.complete(id, stepId, owner, ((Number) step.get("generation")).intValue(), digest);
                    store.db().update("update engine.task_step set committed_result_ref=? where task_id=? and step_id=?",
                            "pg:run/" + step.get("public_id") + "/output", id, stepId);
                }
                case "FAILED", "CANCELLED" -> {
                    fail(id, stepId, step.get("stop_reason") == null ? "PLAN_STEP_FAILED" : step.get("stop_reason").toString());
                    return;
                }
                default -> { /* A linked run owns model execution until its terminal receipt. */ }
            }
        }
        var pending = store.db().queryForObject("select count(*) from engine.task_step where task_id=? and state not in ('SUCCEEDED','SKIPPED')", Integer.class, id);
        if (pending == 0) finish(id, null);
    }

    private void skipCondition(long id, String step, Map<String, Object> row) {
        var skipped = store.db().queryForList("""
                with recursive branch(step_id) as (
                    select ?::varchar union
                    select p.step_id from branch b join engine.task t on t.id=?
                    join engine.plan_step p on p.plan_revision_id=t.selected_plan_revision_id
                        and jsonb_exists(p.depends_on,b.step_id))
                update engine.task_step s set state='SKIPPED',reason_code='CONDITION_FALSE',
                    state_version=state_version+1,updated_at=now()
                from branch b where s.task_id=? and s.step_id=b.step_id and s.state in ('READY','QUEUED','RUNNING')
                returning s.step_id,s.run_id
                """, step, id, id);
        for (var skippedStep : skipped) {
            String name = skippedStep.get("step_id").toString();
            store.db().update("update engine.task_dispatch set state='DONE',updated_at=now() where task_id=? and step_id=?", id, name);
            if (name.equals(step)) {
                store.db().update("update engine.task_step set committed_result_ref=?,result_digest=? where task_id=? and step_id=?",
                        "pg:run/" + row.get("public_id") + "/output",
                        Digest.sha256(Json.canonical(TraceStore.json(row.get("output")))), id, name);
            }
            dispatcher.appendTaskEvent(id, "STEP_FINISHED", Json.tree(Map.of("stepId", name, "state", "SKIPPED", "reasonCode", "CONDITION_FALSE")));
        }
    }

    private void fail(long id, String failedStep, String reason) {
        if (reason.length() > 32) reason = "PLAN_STEP_FAILED";
        if (failedStep != null) {
            store.db().update("update engine.task_step set state='FAILED',reason_code=?,state_version=state_version+1,updated_at=now() where task_id=? and step_id=?",
                    reason, id, failedStep);
            dispatcher.appendTaskEvent(id, "STEP_FINISHED", Json.tree(Map.of("stepId", failedStep, "state", "FAILED", "reasonCode", reason)));
        }
        // Skipping a step fences new run dispatch immediately. A sibling's run proof may
        // have expired independently; settling the original failure must not depend on it.
        store.db().update("""
                update engine.task_step set state='SKIPPED',reason_code='PLAN_ABORTED',state_version=state_version+1,updated_at=now()
                where task_id=? and state in ('QUEUED','READY','RUNNING')
                """, id);
        store.db().update("update engine.task_dispatch set state='DONE',updated_at=now() where task_id=? and state<>'DONE'", id);
        finish(id, reason);
    }

    private void finish(long id, String error) {
        var rows = store.db().queryForList("""
                select step_id,committed_result_ref,result_digest from engine.task_step where task_id=? order by step_id
                """, id);
        String digest = error == null ? Digest.sha256(Json.canonical(Json.tree(rows))) : null;
        String ref = error == null ? "pg:task/" + id + "/steps" : null;
        String terminal = error == null ? "SUCCEEDED" : "USER_CANCEL".equals(error) ? "CANCELLED" : "FAILED";
        var task = store.db().queryForMap("""
                update engine.task set state=?,result_ref=?,result_digest=?,state_version=state_version+1,updated_at=now()
                where id=? returning parent_task_id,input_digest,selected_plan_revision_id
                """, terminal, ref, digest, id);
        store.db().update("""
                insert into engine.subtask_receipt(child_task_id,candidate_revision_id,input_digest,result_digest,result_ref,error_code)
                values(?,?,?,?,?,?)
                """, id, task.get("selected_plan_revision_id"), task.get("input_digest"), digest, ref, error);
        if (!"CANCELLED".equals(terminal)) dispatcher.appendTaskEvent(id, "TASK_FINISHED", Json.tree(Map.of("state", terminal)));
        long parent = TraceStore.number(task, "parent_task_id");
        if (store.db().update("""
                update engine.task set state=?,result_ref=?,result_digest=?,state_version=state_version+1,updated_at=now()
                where id=? and state='RUNNING'
                """, terminal, ref, digest, parent) == 1)
            dispatcher.appendTaskEvent(parent, "TASK_FINISHED", Json.tree(Map.of("state", terminal, "childTaskId", id)));
    }
}
