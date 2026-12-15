package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.DocumentToolkitOperations;
import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** One original document call under the existing application-version grant. */
public record DocumentToolkitInvocation(String runId, long callId, long skillVersionId, String skillCode,
                                        String contractSha256, String argumentsSha256, long createdAt) {
    public static final String TARGET = "doc-toolkit";
    public static final String FIELD = "document_invocation";
    public static final String DOCX_READ = "doc_docx_read";
    public static final String DOCX_WRITE = "doc_docx_write";
    public static final String READ = "doc-toolkit.docx.read";
    public static final String WRITE = "doc-toolkit.docx.write";
    public static final String RECEIPT = "doc-toolkit.receipt.read";
    public static final String FETCH = "doc-toolkit.file.read";
    public static final String RECONCILE = "skill.docx.reconcile";
    private static final Map<String, List<String>> QUERY_ROUTES = Map.of(
            RECEIPT, List.of("GET", "/v1/receipts/{requestId}"),
            FETCH, List.of("GET", "/v1/files/{outputFileId}/download"));
    private static final Set<String> FIELDS = Set.of(
            "run_id", "call_id", "skill_version_id", "skill_code", "contract_sha256", "arguments_sha256", "created_at");

    public DocumentToolkitInvocation {
        if (runId == null || !runId.matches("r_[a-f0-9]{32}") || callId < 1 || skillVersionId < 1
                || DocumentToolkitOperations.forSkill(skillCode) == null
                || contractSha256 == null || !contractSha256.matches("sha256:[a-f0-9]{64}")
                || argumentsSha256 == null || !argumentsSha256.matches("[a-f0-9]{64}") || createdAt < 1) {
            throw invalid();
        }
    }

    public static boolean action(String target, String action) {
        return TARGET.equals(target) && action != null
                && (DocumentToolkitOperations.forAction(action) != null || QUERY_ROUTES.containsKey(action));
    }

    public static boolean route(ServiceRoutePolicy.Route row) {
        if (!action(row.target(), row.action()) || !"skill".equals(row.caller()) || !"delegated".equals(row.mode())
                || row.integrationAllowed()) return false;
        var operation = DocumentToolkitOperations.forAction(row.action());
        if (operation != null) return "POST".equals(row.method()) && operation.path().equals(row.template());
        var query = QUERY_ROUTES.get(row.action());
        return query.getFirst().equals(row.method()) && query.getLast().equals(row.template());
    }

    public boolean permits(String parentAction, String requested, long now) {
        if (createdAt > now || now - createdAt >= 86400) return false;
        boolean execute = "skill.execute".equals(parentAction);
        boolean recovery = "skill.fact.read".equals(parentAction) || RECONCILE.equals(parentAction);
        var operation = DocumentToolkitOperations.forSkill(skillCode);
        if (execute && operation.action().equals(requested)) return true;
        return operation.writes() && (execute && FETCH.equals(requested)
                || recovery && (FETCH.equals(requested) || RECEIPT.equals(requested)));
    }

    public String requestId(SubjectKey subject, ResourceBinding root) {
        if (!IntegrationTaskRoutes.versionRoot(root)) throw invalid();
        String prefix = DocumentToolkitOperations.forSkill(skillCode).docx() ? "docx_" : "doc_";
        return prefix + Digest.sha256(Json.canonical(List.of(
                "agent-platform.document-toolkit.v1", subject.tenantId(), subject.principalId(), root.id(),
                root.versionDigest(), runId, callId, skillVersionId, skillCode, contractSha256, argumentsSha256)));
    }

    public JsonNode request() {
        return Json.tree(Map.of("run_id", runId, "call_id", callId, "skill_version_id", skillVersionId,
                "skill_code", skillCode, "contract_sha256", contractSha256, "arguments_sha256", argumentsSha256,
                "created_at", createdAt));
    }

    public static DocumentToolkitInvocation from(JsonNode request) {
        if (request == null || !request.isObject() || request.size() != FIELDS.size()
                || !FIELDS.stream().allMatch(request::has)) throw invalid();
        return new DocumentToolkitInvocation(request.path("run_id").textValue(), integral(request.path("call_id")),
                integral(request.path("skill_version_id")), request.path("skill_code").textValue(),
                request.path("contract_sha256").textValue(), request.path("arguments_sha256").textValue(),
                integral(request.path("created_at")));
    }

    public JsonNode claims(SubjectKey subject, ResourceBinding root) {
        return Json.tree(Map.of("request_id", requestId(subject, root), "created_at", createdAt,
                "skill_code", skillCode, "skill_version_id", skillVersionId, "contract_sha256", contractSha256));
    }

    private static long integral(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalid();
        return value.longValue();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("DOCUMENT_INVOCATION_INVALID");
    }
}
