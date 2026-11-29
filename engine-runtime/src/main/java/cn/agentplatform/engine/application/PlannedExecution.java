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
    private final TaskDispatcher dispatcher;
    private final String owner = "plan-" + UUID.randomUUID();

    public PlannedExecution(TraceStore store, RunService runs, TaskDispatcher dispatcher) {
        this.store = store;
        this.runs = runs;
        this.dispatcher = dispatcher;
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
                select s.step_id,p.kind,p.target_ref,p.input_bindings,s.run_id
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
                if (!"MODEL".equals(step.get("kind")))
                    throw new PlatformException(409, "PLAN_STEP_UNSUPPORTED", "当前执行器不能执行该步骤类型");
                var bindings = TraceStore.json(step.get("input_bindings"));
                var inputs = bindings.isEmpty() ? Json.tree(Map.of("message", task.get("goal"))) : bindings;
                if (inputs.size() != 1 || !inputs.path("message").isTextual())
                    throw new PlatformException(409, "PLAN_BINDING_UNSUPPORTED", "模型步骤需要文本 message 绑定");
                try {
                    runs.createForTask(app, inputs, Set.of(), actor, runId ->
                        attach(task, stepId, step.get("target_ref").toString(), inputs, runId));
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

    private void attach(Map<String, Object> task, String step, String target, JsonNode inputs, long runId) {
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
        long entry = InitialChatRules.entryId(snapshot);
        FrozenModels.reference(snapshot, entry);
        boolean matched = false;
        for (var model : snapshot.path("dependencyVersions").path("modelRefs")) {
            if (model.path("modelEntryId").asLong() == entry)
                matched = target.equals("model:" + model.path("entry").path("modelName").asText())
                        || target.equals("model:" + entry);
        }
        if (!matched) throw new PlatformException(409, "PLAN_MODEL_MISMATCH", "步骤目标与发布模型不符");
        int attached = store.db().update("""
                update engine.task_step set run_id=?,resolved_input_digest=? where task_id=? and step_id=? and run_id is null
                """, runId, Digest.sha256(Json.canonical(inputs)), id, step);
        if (attached != 1) throw new DuplicateAdmission();
        store.db().update("update engine.task_dispatch set run_id=? where task_id=? and step_id=?", runId, id, step);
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
                        .warn("Plan dispatch retry taskId={} cause={}", id, failure.getClass().getSimpleName(), failure);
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
                       r.public_id,r.output,r.stop_reason
                from engine.task_step s join engine.task_dispatch d using(task_id,step_id)
                join engine.run r on r.id=s.run_id where s.task_id=? and s.state in ('READY','RUNNING')
                order by s.step_id
                """, id);
        for (var step : steps) {
            String stepId = step.get("step_id").toString();
            if (!owner.equals(step.get("lease_owner")) || !Boolean.TRUE.equals(step.get("live"))) {
                var claim = dispatcher.claim(id, stepId, owner, 30);
                if (claim == null) continue;
                step.put("generation", claim.get("generation"));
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
        var pending = store.db().queryForObject("select count(*) from engine.task_step where task_id=? and state<>'SUCCEEDED'", Integer.class, id);
        if (pending == 0) finish(id, null);
    }

    private void fail(long id, String failedStep, String reason) {
        if (reason.length() > 32) reason = "PLAN_STEP_FAILED";
        if (failedStep != null) {
            store.db().update("update engine.task_step set state='FAILED',reason_code=?,state_version=state_version+1,updated_at=now() where task_id=? and step_id=?",
                    reason, id, failedStep);
            dispatcher.appendTaskEvent(id, "STEP_FINISHED", Json.tree(Map.of("stepId", failedStep, "state", "FAILED", "reasonCode", reason)));
        }
        var stopped = store.db().queryForList("""
                update engine.run r set status='CANCELLED',stop_reason='USER_CANCEL',ended_at=now()
                from engine.task_step s where s.task_id=? and r.id=s.run_id and r.status in ('PENDING','RUNNING') returning r.id
                """, Long.class, id);
        for (long run : stopped) {
            store.db().update("""
                    update engine.node_instance set status='CANCELLED',ended_at=now() where run_id=?
                    and status not in ('SUCCEEDED','FAILED','SKIPPED','ABANDONED','CANCELLED')
                    """, run);
            store.db().update("update engine.tool_call set status='ABANDONED' where run_id=? and status in ('REGISTERED','EXECUTING')", run);
            store.event(run, "RUN_FINISHED", Map.of("status", "CANCELLED"));
        }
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
