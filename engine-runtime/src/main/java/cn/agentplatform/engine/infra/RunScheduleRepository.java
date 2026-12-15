package cn.agentplatform.engine.infra;

import cn.agentplatform.engine.domain.RunDispatch;
import cn.agentplatform.engine.domain.RunDispatch.Queue;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.*;

/** PG16 queue locking: short run-row transactions; never hold these locks over external work. */
@Repository
public class RunScheduleRepository {
    private final TraceStore store;
    private final boolean protectedOnly;

    @Autowired
    public RunScheduleRepository(TraceStore store) {
        this(store, false);
    }

    /** Explicit isolated IAM assembly; production IAM deployment remains closed. */
    public RunScheduleRepository(TraceStore store, boolean protectedOnly) {
        this.store = store;
        this.protectedOnly = protectedOnly;
    }

    public RunDispatch claimNext(Queue queue, String owner, Duration lease) {
        return claim(null, queue, owner, lease);
    }

    public RunDispatch claimSpecific(long id, Queue queue, String owner, Duration lease) {
        return claim(id, queue, owner, lease);
    }

    /**
     * 这里领取的是 run 的派发权。持锁递增 dispatchGeneration 后，续租和落账须带当前的 owner 与代次。
     * 单个 node 的 attempt 和执行租约由 TraceStore 单独领取。接管 run 后仍须通过节点租约检查。
     */
    private RunDispatch claim(Long id, Queue queue, String owner, Duration lease) {
        return store.atomic(
                () -> {
                    String kind =
                            queue == Queue.BATCH
                                    ? "r.trigger_type='EVALUATION'"
                                    : "r.trigger_type in ('CHAT','TASK','DEBUG')";
                    String specific = id == null ? "true" : "r.id=?";
                    var args = new ArrayList<Object>();
                    if (id != null) args.add(id);
                    args.add(store.authorityNow());
                    args.add(store.authorityNow());
                    var rows =
                            store.db()
                                    .queryForList(
                                            "select"
                                                + " r.id,r.public_id,r.status,r.trigger_type,r.dispatch_generation,(a.run_id"
                                                + " is not null) as protected from engine.run r"
                                                + " left join engine.run_authority a on"
                                                + " a.run_id=r.id left join engine.evaluation_grant_generation g on"
                                                + " g.run_id=a.run_id and g.generation=a.active_generation where r.status in"
                                                + " ('PENDING','RUNNING','WAITING_APPROVAL') and "
                                                    + kind
                                                    + " and "
                                                    + specific
                                                    + " and not exists(select 1 from engine.task_step ps"
                                                    + " join engine.task pt on pt.id=ps.task_id"
                                                    + " where ps.run_id=r.id and pt.role='PLANNED_EXEC'"
                                                    + " and (ps.state<>'RUNNING' or pt.state<>'RUNNING'))"
                                                    + " and "
                                                    + (id == null
                                                            ? "r.dispatch_next_at<=clock_timestamp()"
                                                            : "(a.run_id is null or"
                                                                  + " r.dispatch_next_at<=clock_timestamp())")
                                                    + " and "
                                                    + (protectedOnly
                                                            ? "a.run_id is not null and "
                                                            : "")
                                                    + " (a.run_id is null or (coalesce(g.grant_expires_at,a.grant_expires_at)>?"
                                                    + " and (a.blocked_reason is null or"
                                                    + " (a.blocked_reason='AUTHORITY_UNAVAILABLE'"
                                                    + " and a.retry_not_before<=?)))) and"
                                                    + " (r.dispatch_until is null or"
                                                    + " r.dispatch_until<=clock_timestamp()) and"
                                                    + " ((r.status in ('PENDING','RUNNING') and (exists(select 1 from engine.node_instance"
                                                    + " n where n.run_id=r.id and (n.status='READY'"
                                                    + " or (n.status='RUNNING' and (n.lease_until"
                                                    + " is null or"
                                                    + " n.lease_until<=clock_timestamp())))) or"
                                                    // 没有 READY 节点也可能需要聚合。受保护运行或最后一个审批
                                                    // 已拒绝、超时的普通运行，在所有节点终止后还需一次派发推进 run 终态。
                                                    + " ((a.run_id is not null or exists(select 1 from engine.node_instance rejected"
                                                    + " where rejected.run_id=r.id and rejected.status='FAILED'"
                                                    + " and (rejected.error->>'semantic'='APPROVAL_REJECTED' or (rejected.error->>'semantic'='APPROVAL_TIMEOUT'"
                                                    + " and (not jsonb_exists(coalesce(rejected.approval_context,'{}'::jsonb),'callId')"
                                                    + " or exists(select 1 from engine.tool_call c where c.run_id=r.id and c.node_instance_id=rejected.id"
                                                    + " and c.id::text=rejected.approval_context->>'callId' and c.status='FAILED'"
                                                    + " and c.error_semantic='APPROVAL_TIMEOUT')))))) and"
                                                    + " r.status='RUNNING' and exists(select 1 from"
                                                    + " engine.node_instance n where n.run_id=r.id)"
                                                    + " and not exists(select 1 from"
                                                    + " engine.node_instance n where n.run_id=r.id"
                                                    + " and n.status not in"
                                                    + " ('SUCCEEDED','FAILED','SKIPPED','ABANDONED','CANCELLED')))))"
                                                    + " or (a.run_id is not null and r.status in ('RUNNING','WAITING_APPROVAL') and "
                                                    + DocumentWriteApprovals.READY + "))"
                                                    + " order by r.dispatch_next_at,r.id limit 1"
                                                    + " for update of r skip locked",
                                            args.toArray());
                    if (rows.isEmpty()) return null;
                    var row = rows.getFirst();
                    long rid = TraceStore.number(row, "id"),
                            generation = TraceStore.number(row, "dispatch_generation") + 1;
                    store.db()
                            .update(
                                    "update engine.run set"
                                        + " dispatch_owner=?,dispatch_until=clock_timestamp()+(? *"
                                        + " interval '1"
                                        + " millisecond'),dispatch_generation=?,status=case when ?"
                                        + " then status else 'RUNNING' end where id=?",
                                    owner,
                                    lease.toMillis(),
                                    generation,
                                    Boolean.TRUE.equals(row.get("protected")),
                                    rid);
                    if (row.get("status").equals("PENDING")
                            && !Boolean.TRUE.equals(row.get("protected"))) {
                        // PLAT-20 T20.1：RUN_STARTED 载荷带运行环境标注（SSE/详情 events 同源）。
                        // 快照列未随 claim 选择（扫描热路径不加宽行），仅在真正发车的这一次按主键补读。
                        var startedPayload = new LinkedHashMap<String, Object>();
                        startedPayload.put("runId", row.get("public_id"));
                        startedPayload.put("triggerType", row.get("trigger_type"));
                        TraceStore.putRuntimeAnnotation(
                                startedPayload,
                                store.db()
                                        .queryForMap(
                                                "select snapshot from engine.run where id=?", rid)
                                        .get("snapshot"));
                        store.event(rid, "RUN_STARTED", startedPayload);
                    }
                    return new RunDispatch(rid, owner, generation, queue);
                });
    }

    public boolean renew(RunDispatch lease, Duration duration) {
        // Busy rows receive no extension. The locking selection retains every authority/expiry
        // predicate, so skipping a heartbeat can never revive an expired or foreign generation.
        return store.db()
                        .update(
                                "with renewable as (select id from engine.run where id=? and"
                                    + " dispatch_owner=? and dispatch_generation=? and"
                                    + " dispatch_until>clock_timestamp() and status not in"
                                    + " ('SUCCEEDED','FAILED','CANCELLED') and not exists (select 1"
                                    + " from engine.node_instance n join engine.model_invocation m on m.node_instance_id=n.id"
                                    + " where n.run_id=engine.run.id and m.status='DISPATCHED'"
                                    + " and m.source_request->>'manifestSha256' is not null) for update skip locked)"
                                    + " update engine.run r set dispatch_until=clock_timestamp()+(?"
                                    + " * interval '1 millisecond') from renewable n where"
                                    + " r.id=n.id",
                                lease.runId(),
                                lease.owner(),
                                lease.generation(),
                                duration.toMillis())
                == 1;
    }

    public boolean valid(RunDispatch lease) {
        return Boolean.TRUE.equals(
                store.db()
                        .queryForObject(
                                "select exists(select 1 from engine.run where id=? and"
                                        + " dispatch_owner=? and dispatch_generation=? and"
                                        + " dispatch_until>clock_timestamp() and status='RUNNING')",
                                Boolean.class,
                                lease.runId(),
                                lease.owner(),
                                lease.generation()));
    }

    public boolean release(RunDispatch lease, Duration delay) {
        return store.db()
                        .update(
                                "update engine.run set"
                                    + " dispatch_owner=null,dispatch_until=null,dispatch_next_at=now()+(?"
                                    + " * interval '1 millisecond') where id=? and dispatch_owner=?"
                                    + " and dispatch_generation=?",
                                delay.toMillis(),
                                lease.runId(),
                                lease.owner(),
                                lease.generation())
                == 1;
    }

    public void wake(long id) {
        store.db()
                .update(
                        "update engine.run set dispatch_next_at=now() where id=? and status not in"
                                + " ('SUCCEEDED','FAILED','CANCELLED')",
                        id);
    }

    public Queue queue(long id) {
        return "EVALUATION"
                        .equals(
                                store.db()
                                        .queryForObject(
                                                "select trigger_type from engine.run where id=?",
                                                String.class,
                                                id))
                ? Queue.BATCH
                : Queue.INTERACTIVE;
    }
}
