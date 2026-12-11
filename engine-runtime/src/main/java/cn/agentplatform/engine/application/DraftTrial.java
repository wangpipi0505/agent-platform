package cn.agentplatform.engine.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;

/** Bind the editor's view to the server's draft and the authenticated actor before admitting a debug run. */
final class DraftTrial {
    private static final Set<String> FIELDS = Set.of("draftRev", "candidateSha256", "tenantId", "principalId", "allowWrites");

    static void freeze(JsonNode snapshot, JsonNode request, Actor actor) {
        ObjectNode binding = Json.object().put("tenantId",actor.tenantId()).put("principalId",actor.principalId())
                .put("allowWrites",false);
        binding.set("draftRev",snapshot.path("draftRev"));
        binding.set("candidateSha256",snapshot.path("candidateSha256"));
        if (request.has("draftTrial")) {
            JsonNode expected = request.get("draftTrial");
            if (!expected.isObject() || expected.size() != FIELDS.size() || !expected.path("allowWrites").isBoolean()
                    || !expected.path("draftRev").isIntegralNumber() || expected.path("draftRev").asLong() < 1
                    || !expected.path("candidateSha256").asText("").matches("[a-f0-9]{64}"))
                throw new PlatformException(400,"DRAFT_TRIAL_INVALID","请重新读取草稿并核对试用设置");
            for (String field : FIELDS) if (!expected.hasNonNull(field))
                throw new PlatformException(400,"DRAFT_TRIAL_INVALID","试用设置缺少已保存草稿或身份");
            if (!actor.tenantId().equals(expected.path("tenantId").textValue())
                    || !actor.principalId().equals(expected.path("principalId").textValue()))
                throw new PlatformException(403,"DRAFT_TRIAL_IDENTITY_CHANGED","试用身份已变更，请使用当前登录身份重新打开");
            if (expected.path("draftRev").asLong() != snapshot.path("draftRev").asLong()
                    || !expected.path("candidateSha256").equals(snapshot.path("candidateSha256")))
                throw new PlatformException(409,"DRAFT_TRIAL_CHANGED","服务器上的草稿已变更，请重新载入并核对");
            binding.put("allowWrites",expected.path("allowWrites").booleanValue());
        }
        boolean writes = binding.path("allowWrites").booleanValue();
        for (JsonNode node : snapshot.path("definition").path("nodes")) {
            if (Set.of("SKILL","RETRIEVE").contains(node.path("type").asText())
                    && !permitted(node.path("skillRef"), writes))
                throw new PlatformException(409,"DRAFT_TRIAL_TOOL_BLOCKED",
                        writes ? "流程含未声明独立确认或副作用不明确的技能" : "流程含非只读技能；需要写入时请显式启用并核对确认要求");
        }
        ObjectNode config = (ObjectNode)snapshot.path("config");
        var available = Json.mapper().createArrayNode();
        for (JsonNode tool : config.path("tools")) if (permitted(tool, writes)) available.add(tool);
        config.set("tools",available);
        ((ObjectNode)snapshot).set("draftTrial",binding);
    }

    private static boolean permitted(JsonNode tool, boolean writes) {
        JsonNode policy = tool.path("execution");
        if (policy.path("readonly").isBoolean() && policy.path("sideEffect").isBoolean()
                && FreshRead.readOnly(tool)) return true;
        JsonNode roles = policy.path("confirmRoles");
        if (!writes || !policy.path("sideEffect").isBoolean() || !policy.path("sideEffect").booleanValue()
                || !roles.isArray() || roles.isEmpty()) return false;
        for (JsonNode role : roles) if (!role.isTextual() || role.textValue().isBlank()) return false;
        return true;
    }

    static boolean matchesReplay(JsonNode binding, JsonNode request) {
        if (request.has("draftTrial")) return binding.equals(request.get("draftTrial"));
        return !binding.path("allowWrites").asBoolean(false);
    }

    private DraftTrial() {}
}
