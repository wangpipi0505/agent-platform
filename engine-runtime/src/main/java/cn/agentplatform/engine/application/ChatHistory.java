package cn.agentplatform.engine.application;

import cn.agentplatform.common.*;
import cn.agentplatform.engine.infra.*;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

/**
 * Prior turn facts are reconstructed by owner and sequence; input JSON cannot supply this history.
 */
public final class ChatHistory {
    private ChatHistory() {}

    /** 新轮受理前核对旧回答的权限快照，权限收窄时不能把旧宽数据重新交给模型。 */
    public static void checkScope(TraceStore store, String sessionId, String code, Actor actor) {
        var rows =
                store.db()
                        .queryForList(
                                "select r.guard_ctx,r.tenant_id,r.principal_id,r.app_code from engine.chat_turn t join"
                                    + " engine.chat_session s on s.public_id=t.session_id join"
                                    + " engine.run r on r.public_id=t.run_public_id where"
                                    + " s.public_id=? and s.tenant_id=? and s.principal_id=? and"
                                    + " s.app_code=?",
                                sessionId,
                                actor.tenantId(),
                                actor.principalId(),
                                code);
        var current = Json.tree(Map.of("roles", actor.roles(), "attributes", actor.attributes()));
        for (var row : rows) {
            requireOwner(row, actor.tenantId(), actor.principalId(), code);
            requireScope(TraceStore.json(row.get("guard_ctx")), current);
        }
    }

    private static void requireScope(JsonNode source, JsonNode current) {
        if (!source.path("roles").isArray()
                || !source.path("attributes").isObject()
                || !current.path("roles").isArray()
                || !current.path("attributes").isObject()) throw changed();
        Set<String> roles = new HashSet<>();
        for (JsonNode role : current.path("roles")) roles.add(role.asText());
        for (JsonNode role : source.path("roles"))
            if (!role.isTextual() || !roles.contains(role.asText())) throw changed();
        var fields = source.path("attributes").fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if (!field.getValue().isArray()) throw changed();
            Set<String> allowed = new HashSet<>();
            for (JsonNode value : current.path("attributes").path(field.getKey()))
                allowed.add(value.asText());
            for (JsonNode value : field.getValue())
                if (!value.isTextual() || !allowed.contains(value.asText())) throw changed();
        }
    }

    private static PlatformException changed() {
        return new PlatformException(403, "CHAT_HISTORY_SCOPE_CHANGED", "会话授权范围已改变，请新建会话后继续");
    }

    public static List<Map<String, Object>> load(TraceStore store, Map<String, Object> run) {
        var session = TraceStore.json(run.get("snapshot")).path("chatSession");
        if (!session.has("sessionId")) return List.of();
        if (!session.path("sessionId").isTextual() || !session.path("turnNo").isIntegralNumber()
                || !session.path("turnNo").canConvertToInt() || session.path("turnNo").intValue() < 1)
            throw changed();
        if (store.db().queryForObject("select count(*) from engine.chat_session where public_id=? and tenant_id=? and principal_id=? and app_code=?",
                Integer.class, session.path("sessionId").textValue(), run.get("tenant_id"), run.get("principal_id"), run.get("app_code")) != 1)
            throw changed();
        var rows =
                store.db()
                        .queryForList(
                                "select t.inputs,r.id,r.trigger_type,r.snapshot,r.status,r.output,r.error,r.guard_ctx,r.tenant_id,r.principal_id,r.app_code, "
                                    + "(select count(*) from engine.tool_call c where c.run_id=r.id and c.status='SUCCEEDED' and c.is_mock=false) as tool_success,"
                                    + "(select max(c.created_at) from engine.tool_call c where c.run_id=r.id and c.status='SUCCEEDED' and c.is_mock=false) as tool_time from"
                                    + " engine.chat_turn t join engine.chat_session s on"
                                    + " s.public_id=t.session_id join engine.run r on"
                                    + " r.public_id=t.run_public_id where s.public_id=? and"
                                    + " s.tenant_id=? and s.principal_id=? and s.app_code=? and"
                                    + " t.turn_no<? order by t.turn_no",
                                session.path("sessionId").asText(),
                                run.get("tenant_id"),
                                run.get("principal_id"),
                                run.get("app_code"),
                                session.path("turnNo").asInt());
        List<Map<String, Object>> history = new ArrayList<>();
        for (var row : rows) {
            // 会话链接不能替代所指运行本身的归属证明；重启后仍先复核，再装配历史回答。
            requireOwner(row, run.get("tenant_id"), run.get("principal_id"), run.get("app_code"));
            // 执行/恢复入口再次校验，不能只依赖前端清空会话或创建前的一次检查。
            requireScope(
                    TraceStore.json(row.get("guard_ctx")), TraceStore.json(run.get("guard_ctx")));
            var input = TraceStore.json(row.get("inputs"));
            history.add(
                    Map.of(
                            "role",
                            "user",
                            "content",
                            input.has("message")
                                    ? input.path("message").asText()
                                    : Json.write(input)));
            var output = TraceStore.json(row.get("output"));
            String text =
                    row.get("status").equals("SUCCEEDED")
                            ? (output.has("text")
                                    ? output.path("text").asText()
                                    : Json.write(output))
                            : "[Previous run "
                                    + row.get("status")
                                    + "] "
                                    + Json.write(TraceStore.json(row.get("error")));
            String scoped=FixedAccountCounts.forStored(store.db(),row);
            if (scoped!=null) text=scoped;
            if (row.get("tool_success") instanceof Number n && n.intValue()>0)
                text += "\n[服务端记录：这一历史轮次有 "+n.intValue()+" 次真实工具成功返回，最后调用时间 "+row.get("tool_time")+"。这是当时的依据，不能代替本轮查询。]";
            history.add(Map.of("role", "assistant", "content", text));
        }
        return history;
    }

    private static void requireOwner(Map<String, Object> row, Object tenant, Object principal, Object code) {
        if (!Objects.equals(tenant, row.get("tenant_id")) || !Objects.equals(principal, row.get("principal_id"))
                || !Objects.equals(code, row.get("app_code"))) throw changed();
    }
}
