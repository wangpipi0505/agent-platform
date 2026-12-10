package cn.agentplatform.model.infra;

import cn.agentplatform.common.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/** Model-send grain, separately aggregated before joining trusted engine run dimensions. */
public final class ModelStatistics {
    // A log commits before the send CAS. Only its tenant-scoped durable reservation can
    // prove NO_SEND; missing historical receipts and unresolved/SENT usage stay conservative.
    static final String SEND_FACT_FILTER =
            "not exists(select 1 from model.quota_reservation q where"
                    + " q.tenant_id=l.tenant_id and q.reservation_id=l.quota_receipt->>'id'"
                    + " and q.status='NO_SEND')";
    private final JdbcTemplate db;

    public ModelStatistics(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> query(Object runIds, Actor actor) {
        actor.requireRole("ADMIN");
        actor.requireRole("SERVICE");
        if (!(runIds instanceof List<?> list)
                || list.size() > 10000
                || list.stream()
                        .anyMatch(
                                v -> !(v instanceof String s) || !s.matches("[A-Za-z0-9_-]{1,80}")))
            throw new PlatformException(400, "INVALID_STATISTICS_QUERY", "内部统计需要最多10000个有效运行标识");
        var ids = new LinkedHashSet<>((List<?>) runIds);
        var tx =
                new TransactionTemplate(
                        new DataSourceTransactionManager(
                                Objects.requireNonNull(db.getDataSource())));
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.setTimeout(15);
        return tx.execute(
                status -> {
                    List<Map<String, Object>> rows = List.of();
                    if (!ids.isEmpty()) {
                        var args = new ArrayList<Object>();
                        args.add(actor.tenantId());
                        args.addAll(ids);
                        String placeholders =
                                String.join(",", Collections.nCopies(ids.size(), "?"));
                        // Missing usage remains null even when successful. knownTokens is a partial
                        // sum,
                        // never a claimed total; a run with no model sends is represented by no
                        // row.
                        rows =
                                db.queryForList(
                                        "select run_id as \"runId\",count(*) calls,count(*)"
                                            + " filter(where status='SUCCEEDED') succeeded,count(*)"
                                            + " filter(where status='FAILED')"
                                            + " failed,sum(total_tokens) as \"knownTokens\",case"
                                            + " when count(*) filter(where total_tokens is null)=0"
                                            + " then sum(total_tokens) end as"
                                            + " \"totalTokens\",count(*) filter(where total_tokens"
                                            + " is null) as \"usageMissingCalls\",count(*)"
                                            + " filter(where usage_reconciliation='PENDING') as"
                                            + " \"usagePendingCalls\",avg(duration_ms) as"
                                            + " \"averageDurationMs\",percentile_cont(0.95) within"
                                            + " group(order by duration_ms) as \"p95DurationMs\""
                                            + " from model.call_log l where tenant_id=? and "
                                                + SEND_FACT_FILTER
                                                + " and run_id in"
                                                + " ("
                                                + placeholders
                                                + ") group by run_id order by run_id",
                                        args.toArray());
                    }
                    return Map.of(
                            "byRun",
                            rows,
                            "snapshotAt",
                            db.queryForObject("select transaction_timestamp()::text", String.class),
                            "consistency",
                            "REPEATABLE_READ",
                            "grain",
                            "MODEL_SEND");
                });
    }

    /**
     * U15（统计页模型用量卡）：按模型条目的计量台账只读聚合（同库 model.call_log，
     * 与 {@link #query} 同一 SEND_FACT_FILTER——NO_SEND 持久预留不冒充用量）。仅服务票据面
     * （SERVICE）且 ADMIN/OPERATOR 可读（U15 角色矩阵：聚合端点统计只读）；聚合不落主体
     * 维度。窗口=最近 days 天（1-30）；行数 ≤100（条目多于 100 时按调用量截断并如实标注）。
     * totalTokens 仍为保守口径：存在未知用量回执的条目只给 knownTokens。
     */
    public Map<String, Object> byEntry(int days, Actor actor) {
        if (!actor.roles().contains("SERVICE") || !Roles.hasAny(actor, Roles.ADMIN, Roles.OPERATOR))
            throw new PlatformException(403, "SYS-MODEL-4031", "当前账号没有此操作权限");
        int window = clampDays(days);
        var tx =
                new TransactionTemplate(
                        new DataSourceTransactionManager(
                                Objects.requireNonNull(db.getDataSource())));
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.setTimeout(15);
        return tx.execute(
                status -> {
                    List<Map<String, Object>> rows =
                            db.queryForList(
                                    "select l.model_entry_id as \"modelEntryId\","
                                        + "max(e.display_name) as \"displayName\","
                                        + "max(p.name) as \"providerName\",count(*) calls,"
                                        + "count(*) filter(where l.status='SUCCEEDED') succeeded,"
                                        + "count(*) filter(where l.status='FAILED') failed,"
                                        + "sum(l.total_tokens) as \"knownTokens\",case when"
                                        + " count(*) filter(where l.total_tokens is null)=0 then"
                                        + " sum(l.total_tokens) end as \"totalTokens\",count(*)"
                                        + " filter(where l.total_tokens is null) as"
                                        + " \"usageMissingCalls\",avg(l.duration_ms) as"
                                        + " \"averageDurationMs\" from model.call_log l"
                                        + " join model.entry e on e.id=l.model_entry_id"
                                        + " join model.provider p on p.id=l.provider_id"
                                        + " where l.tenant_id=? and " + SEND_FACT_FILTER
                                        + " and l.created_at>=now() - make_interval(days => ?)"
                                        + " group by l.model_entry_id order by count(*) desc,"
                                        + " l.model_entry_id limit 100",
                                    actor.tenantId(),
                                    window);
                    var result = new LinkedHashMap<String, Object>();
                    result.put("days", window);
                    result.put("byEntry", rows);
                    result.put(
                            "entryCountTotal",
                            db.queryForObject(
                                    "select count(distinct l.model_entry_id) from model.call_log l"
                                        + " where l.tenant_id=? and " + SEND_FACT_FILTER
                                        + " and l.created_at>=now() - make_interval(days => ?)",
                                    Long.class,
                                    actor.tenantId(),
                                    window));
                    result.put(
                            "snapshotAt",
                            db.queryForObject("select transaction_timestamp()::text", String.class));
                    result.put("consistency", "REPEATABLE_READ");
                    result.put("grain", "MODEL_SEND");
                    return result;
                });
    }

    /** 窗口夹取到 1-30 天（响应 ≤100 行点名 × 日窗口，点数预算不破 100）。 */
    static int clampDays(int days) {
        return Math.min(Math.max(days, 1), 30);
    }
}
