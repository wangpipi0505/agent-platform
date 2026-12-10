package cn.agentplatform.monitor.application;

import cn.agentplatform.common.*;
import cn.agentplatform.monitor.infra.ConsoleReadSources;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.*;
import java.util.*;

/**
 * U15（统计页画像）：只读多源聚合。评测通过率趋势读本库 monitor.evaluation_report
 * （报告创建时间为序列基准，results 内 passed 事实计数）；技能调用 TopN 与模型按条目用量
 * 分别来自 skill-registry/model-gateway 的服务票据面只读投影。运行量趋势不复述——由
 * /admin/operations/trend（engine 权威聚合）承载，前端复用（卡面 §2.3 ①）。
 *
 * <p>容错口径：任一外部来源失败只把该 source 标 unavailable 并附原因，不拖垮整卡，
 * 也不伪造数据（AGENTS.md：不静默用假数据代替真实数据）。响应点数上界：评测日桶 ≤31、
 * 技能行 ≤10、模型行 ≤100，均由查询 LIMIT/窗口校验约束。
 *
 * <p>权限（U15 角色矩阵）：ADMIN 全量；OPERATOR 统计只读；其余 403。确认处理时效
 * （卡⑤）由前端以确认中心 counts+审计推导，不经本服务。
 */
@Service
public class PortraitService {
    private final JdbcTemplate db;
    private final String skillUrl, modelUrl;
    private final RestClient http;
    @org.springframework.beans.factory.annotation.Autowired
    private ConsoleReadSources consoleReadSources;

    public PortraitService(
            JdbcTemplate db,
            @Value("${agent.services.skill:http://127.0.0.1:18083}") String skillUrl,
            @Value("${agent.services.model:http://127.0.0.1:18084}") String modelUrl) {
        this.db = db;
        this.skillUrl = skillUrl;
        this.modelUrl = modelUrl;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1200);
        factory.setReadTimeout(2500);
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    public Map<String, Object> portrait(int days) {
        Actor actor = Actor.current();
        if (!Roles.hasAny(actor, Roles.ADMIN, Roles.OPERATOR))
            throw new PlatformException(403, "SYS-APP-4031", "当前账号没有此操作权限");
        int window = Math.min(Math.max(days, 1), 30);
        Instant to = Instant.now();
        Instant from = to.minus(Duration.ofDays(window));
        var result = new LinkedHashMap<String, Object>();
        result.put("days", window);
        result.put("from", from.toString());
        result.put("to", to.toString());
        result.put("evaluations", evaluations(actor.tenantId(), from, to));
        result.put("skills", source(() -> skillTop(actor, from, to), "skill"));
        result.put("models", source(() -> modelUsage(actor, window), "model"));
        result.put("traceId", org.slf4j.MDC.get("traceId"));
        return result;
    }

    /**
     * 评测通过率日序列：created_at 按天分桶；passed 直接计 results 数组内布尔事实，
     * 口径与 EvaluationRules.summary 一致（passed=true 才算通过），不二次推断。
     */
    private Map<String, Object> evaluations(String tenant, Instant from, Instant to) {
        var rows =
                db.queryForList(
                        """
                        select extract(epoch from date_trunc('day', created_at)) as "bucketEpoch",
                               count(*) as reports,
                               coalesce(sum(jsonb_array_length(results)),0) as cases,
                               coalesce(sum((select count(*) from jsonb_array_elements(results) e
                                              where (e->>'passed')='true')),0) as passed
                          from monitor.evaluation_report
                         where tenant_id=? and created_at>=? and created_at<?
                         group by 1 order by 1
                        """,
                        tenant,
                        java.sql.Timestamp.from(from),
                        java.sql.Timestamp.from(to));
        var daily = new ArrayList<Map<String, Object>>();
        for (var row : rows) {
            long reports = number(row.get("reports"));
            long cases = number(row.get("cases"));
            long passed = number(row.get("passed"));
            var point = new LinkedHashMap<String, Object>();
            point.put(
                    "date",
                    Instant.ofEpochSecond(
                                    row.get("bucketEpoch") instanceof Number n ? n.longValue() : 0L)
                            .toString());
            point.put("reports", reports);
            point.put("cases", cases);
            point.put("passed", passed);
            point.put("passRate", cases == 0 ? null : Math.round(passed * 10000.0 / cases) / 10000.0);
            daily.add(point);
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("daily", daily);
        result.put("snapshotAt", db.queryForObject("select transaction_timestamp()::text", String.class));
        result.put("windowBasis", "REPORT_CREATED_AT");
        return result;
    }

    private Map<String, Object> skillTop(Actor actor, Instant from, Instant to) {
        String path = "/internal/statistics/top";
        String token = consoleReadSources == null
                ? ServiceTokens.issue(actor)
                : consoleReadSources.token("skill", "GET", path);
        var uri = UriComponentsBuilder.fromUriString(skillUrl + path)
                .queryParam("from", from.toString())
                .queryParam("to", to.toString())
                .queryParam("limit", 10)
                .build()
                .encode()
                .toUriString();
        Map<?, ?> body = http.get().uri(uri).header("Authorization", "Bearer " + token).retrieve().body(Map.class);
        if (body == null || !"OK".equals(body.get("code")) || !(body.get("data") instanceof List<?> rows))
            throw new PlatformException(502, "PORTRAIT_SOURCE_INVALID", "统计来源返回不可读");
        var top = new ArrayList<Map<String, Object>>();
        for (var row : rows) {
            if (row instanceof Map<?, ?> item) {
                @SuppressWarnings("unchecked")
                var cast = (Map<String, Object>) item;
                if (top.size() < 10) top.add(cast);
            }
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("top", top);
        result.put("limit", 10);
        return result;
    }

    private Map<String, Object> modelUsage(Actor actor, int window) {
        String path = "/internal/usage/by-entry";
        String token = consoleReadSources == null
                ? ServiceTokens.issue(actor)
                : consoleReadSources.token("model", "GET", path);
        var uri =
                UriComponentsBuilder.fromUriString(modelUrl + path)
                        .queryParam("days", window)
                        .build()
                        .encode()
                        .toUriString();
        Map<?, ?> body = http.get().uri(uri).header("Authorization", "Bearer " + token).retrieve().body(Map.class);
        if (body == null || !"OK".equals(body.get("code")) || !(body.get("data") instanceof Map<?, ?> data))
            throw new PlatformException(502, "PORTRAIT_SOURCE_INVALID", "统计来源返回不可读");
        @SuppressWarnings("unchecked")
        var result = new LinkedHashMap<>((Map<String, Object>) data);
        return result;
    }

    /** 单来源容错：失败只降级该 source，不冒充空数据（available=false + 原因）。 */
    private Map<String, Object> source(java.util.function.Supplier<Map<String, Object>> read, String key) {
        var result = new LinkedHashMap<String, Object>();
        try {
            var data = read.get();
            result.putAll(data);
            result.put("available", true);
        } catch (RuntimeException e) {
            result.put("available", false);
            result.put("reason", e.getMessage() == null ? "来源暂不可用" : e.getMessage());
        }
        return result;
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }
}
