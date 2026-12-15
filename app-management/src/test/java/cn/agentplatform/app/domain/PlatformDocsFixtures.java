package cn.agentplatform.app.domain;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Synthetic registry replies for validating EX-10 intake; never used as release evidence. */
public final class PlatformDocsFixtures {
    public static final String ORIGIN = "http://127.0.0.1:18087";
    public static final String ENVIRONMENT = "test";

    private PlatformDocsFixtures() {}

    public static ArrayNode receipts() {
        return receipts(2, 3);
    }

    public static ArrayNode receipts(int profileRev, int bindingRev) {
        var receipts = Json.mapper().createArrayNode();
        for (var operation : PlatformDocumentRoute.OPERATIONS) {
            var definition = Json.object();
            definition.put("code", operation.skillCode()).put("type", "HTTP").put("invocationKind", "SYNC")
                    .put("httpMethod", "POST").put("authScheme", "NONE").put("endpoint", ORIGIN + operation.path())
                    .put("timeoutMs", operation.timeoutMs()).put("riskLevel", operation.writes() ? "CONFIRM_REQUIRED" : "READ_ONLY");
            definition.putObject("inputSchema").put("type", "object");
            definition.putObject("outputSchema").put("type", "object");
            var guard = definition.putObject("guard");
            guard.putArray("roles").add("EDITOR");
            guard.putObject("attributes");
            var execution = definition.putObject("execution");
            execution.put("readonly", !operation.writes()).put("sideEffect", operation.writes()).put("idempotent", !operation.writes());
            definition.putArray("bindingRefs").addObject().put("profileId", "doc-toolkit").put("profileRev", profileRev)
                    .put("bindingId", "doc-toolkit").put("bindingRev", bindingRev).put("environment", ENVIRONMENT)
                    .put("operation", operation.connectionOperation());
            if (operation.writes()) {
                execution.putArray("confirmRoles").add("APPROVER");
                definition.putObject("reconciliation").put("endpoint", ORIGIN + "/v1/receipts/{idempotencyKey}")
                        .put("idempotencyKeyPath", "$.requestId").put("donePath", "$.state").put("doneValue", "SUCCEEDED")
                        .put("notAppliedValue", "NOT_APPLIED").put("resultPath", "$.result");
                definition.putObject("returnSpec").putObject("artifactSources").putObject("$.outputFileId")
                        .putObject("retrieve").put("url", ORIGIN + "/v1/files/{value}/download")
                        .put("method", "GET").put("authScheme", "NONE");
            }
            int versionId = 101 + receipts.size();
            var published = receipts.addObject().put("code", operation.skillCode()).put("version", 2).put("versionNo", 2)
                    .put("id", versionId).put("skillVersionId", versionId).put("status", "PUBLISHED")
                    .put("skillStatus", "PUBLISHED").put("registered", true);
            published.set("definition", definition);
            rehash(published);
        }
        return receipts;
    }

    public static void rehash(ObjectNode result) {
        String sha = Digest.sha256(Json.canonical(result.path("definition")));
        result.put("sha256", sha).put("digest", sha);
    }
}
