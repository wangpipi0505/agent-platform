package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Set;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

/** One exact model classification request for a DOCX draft under the portal acceptance action. */
public record DocumentSkillSelection(DocumentToolkitPreview draft, String requestSha256) {
    public static final String FIELD = "document_selection";
    public static final String ACCEPTANCE_ACTION = "proxy.skill.post.SkillController.acceptance";
    public static final String MODEL_ACTION = "model.chat";
    public static final String MODEL_PATH = "/internal/model/chat";
    private static final Set<String> FIELDS = Set.of("draft", "request_sha256");

    public DocumentSkillSelection {
        if (draft == null || requestSha256 == null || !requestSha256.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("DOCUMENT_SELECTION_INVALID");
    }

    public static boolean modelAction(String target, String action) {
        return "model".equals(target) && MODEL_ACTION.equals(action);
    }

    public static DocumentSkillSelection bind(DocumentToolkitPreview draft, JsonNode modelRequest) {
        return new DocumentSkillSelection(draft, Digest.sha256(Json.canonical(modelRequest)));
    }

    public JsonNode specification() {
        return Json.tree(Map.of("draft", draft.request(), "request_sha256", requestSha256));
    }

    public static DocumentSkillSelection from(JsonNode value) {
        if (value == null || !value.isObject() || value.size() != FIELDS.size() || !FIELDS.stream().allMatch(value::has))
            throw new IllegalArgumentException("DOCUMENT_SELECTION_INVALID");
        return new DocumentSkillSelection(DocumentToolkitPreview.from(value.path("draft")), value.path("request_sha256").textValue());
    }

    public static void verifyModelRequest(JsonNode body) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt) || !jwt.hasClaim(FIELD)) return;
        var verified = AuthorityContext.current();
        if (!"skill".equals(verified.caller()) || !modelAction(verified.call().target(), verified.call().action()))
            throw AuthorityProtocol.denied();
        var selection = from(Json.tree(jwt.getClaims().get(FIELD)));
        AuthorityProtocol.same(selection, bind(selection.draft(), body));
        if (!body.path("toolDefinitions").isArray() || body.path("toolDefinitions").size() != 1
                || !selection.draft().skillCode().equals(body.at("/toolDefinitions/0/function/name").asText())
                || !"EVALUATION".equals(body.path("callKind").textValue())
                || !body.path("modelEntryId").isIntegralNumber() || body.path("modelEntryId").asLong() < 1
                || !body.path("messages").isArray() || body.path("messages").size() != 1
                || !"user".equals(body.at("/messages/0/role").textValue())) throw AuthorityProtocol.denied();
    }
}
