package cn.agentplatform.engine.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.engine.infra.RuntimeClients;
import cn.agentplatform.engine.infra.TraceStore;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/** Local predicates have no tools, model, or outbound execution channel. */
@Service
public class PlanConditions {
    private final TraceStore store;
    private final RuntimeClients clients;
    private ResourceManifestService resourceManifest;

    public PlanConditions(TraceStore store, RuntimeClients clients) {
        this.store = store;
        this.clients = clients;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void resourceManifest(ResourceManifestService manifest) {
        resourceManifest = manifest;
    }

    void prepare(Map<String, Object> task, Map<String, Object> step, Actor actor) {
        String target = step.get("target_ref").toString();
        var dependencies = TraceStore.json(step.get("depends_on"));
        String upstream = target.startsWith("expr:exists:") ? target.substring("expr:exists:".length()) : "";
        if (!target.equals("expr:true") && !target.equals("expr:false")
                && (upstream.isEmpty() || !dependencies.isArray() || !contains(dependencies, upstream)))
            throw new PlatformException(409, "PLAN_CONDITION_UNSUPPORTED", "条件仅支持布尔常量或声明依赖的已提交结果");
        if (!TraceStore.json(step.get("input_bindings")).isEmpty())
            throw new PlatformException(409, "PLAN_BINDING_UNSUPPORTED", "条件输入须由固定依赖确定");
        String app = task.get("app_code").toString();
        String release = task.get("config_release_id").toString();
        boolean legacy = release.startsWith("appver-");
        var published = legacy || resourceManifest == null ? clients.publishedForRuntime(app, actor)
                : clients.publishedForRuntime(app, actor, resourceManifest.environment());
        long version = published.path("appVersionId").asLong(published.path("versionId").asLong());
        String digest = published.path("candidateSha256").asText();
        boolean samePublication = legacy ? release.equals("appver-" + version) && task.get("config_digest").equals(digest)
                : release.equals(published.path("configReleaseId").asText())
                    && task.get("config_digest").equals(published.path("releaseDigest").asText());
        if (version <= 0 || !samePublication)
            throw new PlatformException(409, "APP_PUBLICATION_CHANGED", "条件步骤的发布版本已变化");
        long id = TraceStore.number(task, "id");
        String stepId = step.get("step_id").toString();
        var definition = Json.tree(Map.of("type", "CONDITION", "target", target, "dependsOn", dependencies));
        store.atomic(() -> {
            var rows = store.db().queryForList("""
                    select s.run_id from engine.task t join engine.task_step s on s.task_id=t.id
                    where t.id=? and s.step_id=? and t.state='ACCEPTED' for update of t,s
                    """, id, stepId);
            if (rows.isEmpty() || rows.getFirst().get("run_id") != null) return null;
            String run = "r_" + UUID.randomUUID().toString().replace("-", "");
            long rid = store.db().queryForObject("""
                    insert into engine.run(public_id,app_code,app_version_id,trigger_type,status,principal_id,tenant_id,
                            input_ref,version_refs,guard_ctx,budget,snapshot,inputs)
                    values(?,?,?,'PLAN_LOCAL','PENDING',?,?,?,'{}','{}','{}',?::jsonb,?::jsonb) returning id
                    """, Long.class, run, app, version, actor.principalId(), actor.tenantId(), task.get("input_ref"),
                    Json.write(Map.of("candidateSha256", digest, "planRevisionId", task.get("selected_plan_revision_id"),
                            "stepId", stepId)), Json.write(definition));
            store.db().update("""
                    insert into engine.node_instance(run_id,node_def_id,step_seq,node_type,status,definition)
                    values(?,?,1,'CONDITION','READY',?::jsonb)
                    """, rid, stepId, Json.write(definition));
            store.db().update("update engine.task_step set run_id=?,resolved_input_digest=? where task_id=? and step_id=?",
                    rid, Digest.sha256(Json.canonical(definition)), id, stepId);
            store.db().update("update engine.task_dispatch set run_id=? where task_id=? and step_id=?", rid, id, stepId);
            return null;
        });
    }

    private static boolean contains(JsonNode dependencies, String upstream) {
        for (var dep : dependencies) if (upstream.equals(dep.asText())) return true;
        return false;
    }

    boolean evaluate(long task, String step, long run) {
        var node = store.db().queryForMap("""
                select n.id,n.definition,d.dispatch_key from engine.task_step s
                join engine.task_dispatch d using(task_id,step_id)
                join engine.task t on t.id=s.task_id join engine.plan_step p
                  on p.plan_revision_id=t.selected_plan_revision_id and p.step_id=s.step_id and p.kind='CONDITION'
                join engine.run r on r.id=s.run_id and r.trigger_type='PLAN_LOCAL' and r.status='PENDING'
                  and r.tenant_id=t.tenant_id and r.principal_id=t.principal_id and r.app_code=t.app_code
                join engine.node_instance n on n.run_id=r.id and n.node_type='CONDITION'
                  and n.definition->>'target'=p.target_ref and n.status='READY'
                where s.task_id=? and s.step_id=? and r.id=? and s.state='RUNNING' and d.state='LEASED'
                for update of r,n
                """, task, step, run);
        String target = TraceStore.json(node.get("definition")).path("target").asText();
        boolean yes = target.equals("expr:true") || (target.startsWith("expr:exists:") && Boolean.TRUE.equals(
                store.db().queryForObject("""
                        select exists(select 1 from engine.task_step where task_id=? and step_id=? and state='SUCCEEDED'
                          and result_digest is not null and committed_result_ref is not null)
                        """, Boolean.class, task, target.substring("expr:exists:".length()))));
        var output = Json.tree(Map.of("conditionResult", yes));
        String json = Json.write(output);
        store.db().update("""
                insert into engine.attempt(node_instance_id,attempt_no,status,idempotency_key,request_snapshot_ref,
                    request_snapshot,response,ended_at) values(?,1,'SUCCEEDED',?, ?,?::jsonb,?::jsonb,now())
                """, node.get("id"), node.get("dispatch_key"), "pg:task/" + task + "/steps/" + step,
                node.get("definition").toString(), json);
        store.db().update("""
                update engine.node_instance set status='SUCCEEDED',output=?::jsonb,output_digest=?,started_at=now(),ended_at=now()
                where id=?
                """, json, Digest.sha256(Json.canonical(output)), node.get("id"));
        store.db().update("update engine.run set status='SUCCEEDED',output=?::jsonb,stop_reason='CONDITION_EVALUATED',ended_at=now() where id=?", json, run);
        store.event(run, "RUN_FINISHED", Map.of("status", "SUCCEEDED", "conditionResult", yes));
        return yes;
    }
}
