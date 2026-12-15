package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.DocumentToolkitOperations;
import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A portal editor's validation of one exact document draft, before production execution is enabled. */
public record DocumentToolkitPreview(String skillCode, long skillVersionId, String contractSha256) {
    public static final String FIELD = "document_preview";
    public static final String PATH = "/v1/docx/preview";
    public static final String ACTION = "doc-toolkit.docx.preview";
    public static final String FORMAT_PATH = "/v1/preview";
    public static final String FORMAT_ACTION = "doc-toolkit.preview";
    public static final String DRAFT_ACTION = "proxy.skill.post.SkillController.connection";
    public static final String APPROVED_CONNECTION_ACTION = "app.connection.resolve";
    public static final String RESOLVE_TEMPLATE = "/internal/connection-profiles/{profileId}/versions/{profileRev}/resolve";
    public static final String PROFILE = "doc-toolkit";
    private static final Set<String> FIELDS = Set.of("skill_code", "skill_version_id", "contract_sha256");

    public DocumentToolkitPreview {
        if (DocumentToolkitOperations.forSkill(skillCode) == null
                || skillVersionId < 1 || contractSha256 == null || !contractSha256.matches("sha256:[0-9a-f]{64}"))
            throw new IllegalArgumentException("DOCUMENT_PREVIEW_INVALID");
    }

    public String operation() {
        var operation = DocumentToolkitOperations.forSkill(skillCode);
        var name = operation.connectionOperation();
        return name.substring(name.indexOf('.') + 1);
    }

    public String endpointPath() {
        return DocumentToolkitOperations.forSkill(skillCode).docx() ? PATH : FORMAT_PATH;
    }

    public String action() {
        return DocumentToolkitOperations.forSkill(skillCode).docx() ? ACTION : FORMAT_ACTION;
    }

    public boolean acceptsDestination(String target, String action) {
        return lookupAction(target, action)
                || (DocumentToolkitInvocation.TARGET.equals(target) && action().equals(action));
    }

    public static boolean previewAction(String target, String action) {
        return DocumentToolkitInvocation.TARGET.equals(target) && (ACTION.equals(action) || FORMAT_ACTION.equals(action));
    }

    public static boolean lookupAction(String target, String action) {
        return "app".equals(target) && APPROVED_CONNECTION_ACTION.equals(action);
    }

    public static boolean route(ServiceRoutePolicy.Route route) {
        String path = ACTION.equals(route.action()) ? PATH : FORMAT_PATH;
        return previewAction(route.target(), route.action()) && "POST".equals(route.method())
                && path.equals(route.template()) && "skill".equals(route.caller())
                && "delegated".equals(route.mode()) && !route.integrationAllowed();
    }

    public JsonNode request() {
        return Json.tree(Map.of("skill_code", skillCode, "skill_version_id", skillVersionId,
                "contract_sha256", contractSha256));
    }

    public static DocumentToolkitPreview from(JsonNode value) {
        if (value == null || !value.isObject() || value.size() != FIELDS.size() || !FIELDS.stream().allMatch(value::has))
            throw new IllegalArgumentException("DOCUMENT_PREVIEW_INVALID");
        return coordinates(value);
    }

    private static DocumentToolkitPreview coordinates(JsonNode value) {
        var version = value.path("skill_version_id");
        if (!version.isIntegralNumber() || !version.canConvertToLong()) throw new IllegalArgumentException("DOCUMENT_PREVIEW_INVALID");
        return new DocumentToolkitPreview(value.path("skill_code").textValue(), version.longValue(),
                value.path("contract_sha256").textValue());
    }

    public String previewId(SubjectKey subject, String operationId) {
        return "docprev_" + Digest.sha256(Json.canonical(List.of("document-toolkit.preview.v1",
                subject.tenantId(), subject.principalId(), operationId, skillCode, skillVersionId, contractSha256)));
    }

    public JsonNode claims(SubjectKey subject, String operationId) {
        var result = (ObjectNode) request();
        result.put("preview_id", previewId(subject, operationId));
        return result;
    }

    public static DocumentToolkitPreview verify(JsonNode claims, SubjectKey subject, String operationId) {
        if (claims == null || !claims.isObject() || operationId == null || operationId.isBlank()) throw AuthorityProtocol.denied();
        try {
            var preview = coordinates(claims);
            AuthorityProtocol.same(Json.canonical(preview.claims(subject, operationId)), Json.canonical(claims));
            return preview;
        } catch (IllegalArgumentException invalid) {
            throw AuthorityProtocol.denied();
        }
    }
}
