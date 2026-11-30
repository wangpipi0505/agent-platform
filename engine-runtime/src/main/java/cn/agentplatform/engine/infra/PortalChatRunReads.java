package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.PortalRuntimeRoutes;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "agent.security.mode", havingValue = "iam")
public final class PortalChatRunReads {
    private static final String OWNED_PORTAL_SESSION = """
            from engine.run r
            join engine.chat_turn t on t.run_public_id=r.public_id
            join engine.chat_session s on s.public_id=t.session_id
            join engine.run_authority a on a.run_id=r.id
            where r.tenant_id=? and r.principal_id=? and r.app_code=?
              and s.tenant_id=r.tenant_id and s.principal_id=r.principal_id and s.app_code=r.app_code
              and a.tenant_id=r.tenant_id and a.principal_id=r.principal_id
              and a.source_kind='PORTAL' and a.root_kind='portal-chat-session'
              and a.root_id=r.app_code || '@' || s.public_id
              and coalesce(a.blocked_reason,'') not in ('AUTHORITY_DENIED','AUTHORITY_EXPIRED')
            """;
    private static final String RECENT_RUNS = """
            select r.public_id as "runId",r.status,r.started_at as "startedAt",r.ended_at as "endedAt"
            """ + OWNED_PORTAL_SESSION + " order by r.id desc limit 200";
    private static final String OWNED_CHAT_RUN = """
            select r.id,r.status,r.event_seq,r.stop_reason,r.error,r.output
            """ + OWNED_PORTAL_SESSION + " and r.public_id=?";
    private final TraceStore store;
    private final PortalRuntimeAccess access;

    public PortalChatRunReads(TraceStore store, PortalRuntimeAccess access) {
        this.store = store;
        this.access = access;
    }

    public List<Map<String, Object>> recent(String app, Actor actor) {
        AuthorityContext.requireFor(actor, PortalRuntimeRoutes.appResource(app));
        // The existing collection route already checks the current app grant at ingress.
        return store.db().queryForList(RECENT_RUNS, actor.tenantId(), actor.principalId(), app);
    }

    public Map<String, Object> status(String id, String app, Actor actor) {
        var run = requireOwnedRun(id, app, actor);
        var result = new LinkedHashMap<String, Object>();
        result.put("runId", id);
        result.put("appCode", app);
        result.put("status", run.get("status"));
        result.put("eventsWatermark", run.get("event_seq"));
        result.put("nodes", List.of());
        if ("SUCCEEDED".equals(run.get("status"))) {
            JsonNode text = TraceStore.json(run.get("output")).path("text");
            if (text.isTextual()) result.put("output", Map.of("text", text.textValue()));
        }
        if ("FAILED".equals(run.get("status"))) {
            String reason = reason(run);
            result.put("reason", reason);
            result.put("error", Map.of("code", reason, "semantic", reason, "message", "本次运行失败（" + reason + "）"));
        }
        return result;
    }

    private static String reason(Map<String, Object> run) {
        var error = TraceStore.json(run.get("error"));
        for (var value : List.of(error.path("semantic").asText(""), error.path("code").asText(""),
                java.util.Objects.toString(run.get("stop_reason"), ""))) {
            if (value.matches("[A-Z][A-Z0-9_-]{1,63}")) return value;
        }
        return "RUN_FAILED";
    }

    public record Event(long seq, String type, Map<String, String> payload) {}

    public List<Event> events(String id, String app, Actor actor, long after) {
        long run = TraceStore.number(requireOwnedRun(id, app, actor), "id");
        // Only durable lifecycle frames. Internal event payloads can contain prompts and material.
        return store.db().query("""
                select seq,type,payload->>'status' as status
                from engine.run_event
                where run_id=? and seq>? and type in ('RUN_STARTED','RUN_FINISHED')
                order by seq limit 200
                """, (rs, n) -> {
            String status = rs.getString("status");
            return new Event(rs.getLong("seq"), rs.getString("type"),
                    status == null ? Map.of() : Map.of("status", status));
        }, run, after);
    }

    public long cursor(String header, Long query) {
        if (header == null && query == null) return 0L;
        try {
            long value = header == null ? query : Long.parseLong(header);
            if (value >= 0 && (query == null || value == query)) return value;
        } catch (NumberFormatException ignored) {
            // A malformed resume cursor cannot silently restart from zero.
        }
        throw new PlatformException(400, "EVENT_CURSOR", "事件游标无效");
    }

    public List<Map<String, Object>> semanticResults(String id, String app, Actor actor) {
        return store.semanticResults(TraceStore.number(requireOwnedRun(id, app, actor), "id"));
    }

    private Map<String, Object> requireOwnedRun(String id, String app, Actor actor) {
        AuthorityContext.requireFor(actor, PortalRuntimeRoutes.runReadResource(app, id));
        access.current().requireView(app);
        var rows = store.db().queryForList(OWNED_CHAT_RUN, actor.tenantId(), actor.principalId(), app, id);
        if (rows.size() != 1) throw new PlatformException(403, "SYS-AUTH-403", "当前授权不允许访问此运行");
        return rows.getFirst();
    }
}
