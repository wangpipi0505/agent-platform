package cn.agentplatform.engine.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.TraceContextFilter;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Tenant operations see bounded diagnostic metadata. Runtime-owner APIs still own message and result content. */
@RestController
public class ConsoleRuntimeController {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ConsoleRuntimeController.class);
    private final JdbcTemplate db;

    public ConsoleRuntimeController(JdbcTemplate db) {
        this.db = db;
    }

    @GetMapping("/admin/console/runs/{id}")
    public Object run(@PathVariable String id, @RequestParam(required = false) String appCode) {
        var row = require(db.queryForList("""
                select public_id as "runId", app_code as "appCode", status, stop_reason as "stopReason",
                       trigger_type as "triggerType", started_at as "startedAt", ended_at as "endedAt",
                       event_seq as "eventsWatermark"
                  from engine.run where tenant_id=? and public_id=? and trigger_type in ('CHAT','TASK')
                """, reader().tenantId(), id), appCode);
        if (row.get("stopReason") instanceof String reason)
            row.put("diagnostics", Map.of("error", Map.of("code", reason)));
        return ApiResponse.ok(row);
    }

    @GetMapping("/admin/console/tasks/{id}")
    public Object task(@PathVariable String id, @RequestParam(required = false) String appCode) {
        var actor = reader();
        var row = require(db.queryForList("""
                select id, public_id as "taskId", app_code as "appCode", state, state_version as "stateVersion",
                       mode, purpose, principal_id as "principalId", created_at as "createdAt"
                  from engine.task where tenant_id=? and public_id=?
                """, actor.tenantId(), id), appCode);
        var internalId = row.remove("id");
        row.put("steps", db.queryForList(
                "select step_id, state, attempt_no from engine.task_step where task_id=? order by step_id", internalId));
        row.put("subtasks", db.queryForList("""
                select public_id as task_id, role, state from engine.task
                 where tenant_id=? and parent_task_id=? and app_code=? order by id
                """, actor.tenantId(), internalId, row.get("appCode")));
        row.put("availableActions", List.of());
        return ApiResponse.ok(row);
    }

    @GetMapping("/admin/console/sessions/{id}")
    public Object session(@PathVariable String id, @RequestParam(required = false) String appCode) {
        var row = require(db.queryForList("""
                select public_id as "sessionId", app_code as "appCode", principal_id as "principalId",
                       created_at as "createdAt", next_turn - 1 as "turnCount"
                  from engine.chat_session where tenant_id=? and public_id=?
                    and not (jsonb_exists(snapshot, 'evaluationConversation'))
                """,
                reader().tenantId(), id), appCode);
        return ApiResponse.ok(row);
    }

    private static Actor reader() {
        Actor actor = Actor.current();
        actor.requireRole("ADMIN");
        return actor;
    }

    private static Map<String, Object> require(List<Map<String, Object>> rows, String appCode) {
        if (rows.isEmpty()) throw new PlatformException(404, "NOT_FOUND", "记录不存在或不可见");
        var row = rows.getFirst();
        if (appCode != null && !appCode.equals(row.get("appCode"))) {
            LOG.info("AUDIT CONSOLE_READ_SCOPE_DENIED tenant={} principal={} traceId={}",
                    Actor.current().tenantId(), Actor.current().principalId(), TraceContextFilter.current());
            throw new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许访问此应用");
        }
        return row;
    }
}
