package cn.agentplatform.skill.infra;

import cn.agentplatform.common.DocumentToolkitOperations;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.DocumentToolkitInvocation;
import cn.agentplatform.common.authority.DocumentToolkitPreview;
import cn.agentplatform.skill.domain.SkillRules;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
public final class DocumentToolkitAccess {
    private static final String RUNTIME_KEY = "_verifiedDocumentToolkitInvocation";
    private final ObjectProvider<CurrentAuthorityClient> client;
    private final String allowedOrigin;

    public DocumentToolkitAccess(ObjectProvider<CurrentAuthorityClient> client,
                                 @Value("${agent.document-toolkit.origin:}") String allowedOrigin) {
        this.client = client;
        this.allowedOrigin = allowedOrigin.replaceAll("/+$", "");
        if (!this.allowedOrigin.isEmpty() && !this.allowedOrigin.equals(origin(URI.create(this.allowedOrigin)))) {
            throw new IllegalArgumentException("DOCUMENT_TOOLKIT_ORIGIN_INVALID");
        }
    }

    public static boolean skill(String code) {
        return DocumentToolkitOperations.forSkill(code) != null;
    }

    static DocumentToolkitInvocation invocation(Map<String, Object> contract) {
        return contract.get(RUNTIME_KEY) instanceof DocumentToolkitInvocation value ? value : null;
    }

    Map<String, Object> bind(Map<String, Object> approved, DocumentToolkitInvocation invocation) {
        requireApproved(approved, DocumentToolkitOperations.forSkill(invocation.skillCode()));
        var contract = new LinkedHashMap<>(approved);
        contract.put(RUNTIME_KEY, invocation);
        return Collections.unmodifiableMap(contract);
    }

    URI previewEndpoint(Map<String, Object> approved, DocumentToolkitPreview preview) {
        requireApproved(approved, DocumentToolkitOperations.forSkill(preview.skillCode()));
        var endpoint = allowedOrigin + preview.endpointPath();
        ApprovedConnectionExecution.check(approved, endpoint, "POST");
        return URI.create(endpoint);
    }

    String previewBearer(DocumentToolkitPreview preview) {
        var configured = client.getIfAvailable();
        if (configured == null) throw denied();
        return "Bearer " + configured.forwardDocumentPreview(AuthorityContext.current(), preview.action(), preview).value();
    }

    String previewId(DocumentToolkitPreview preview) {
        var parent = AuthorityContext.current();
        return preview.previewId(parent.delegation().subject(), parent.operation().operationId());
    }

    private void requireApproved(Map<String, Object> approved, DocumentToolkitOperations.Operation operation) {
        if (!(approved.get(ApprovedConnectionExecution.KEY) instanceof ApprovedConnectionExecution connection)
                || !"doc-toolkit".equals(connection.bindingId()) || !"HTTP_SYNC".equals(connection.protocol())
                || !"NONE".equals(connection.authKind()) || !allowedOrigin.equals(origin(URI.create(connection.baseEndpoint())))) {
            throw denied();
        }
        boolean writes = operation.writes();
        if (!operation.skillCode().equals(approved.get("code"))
                || !(approved.get("execution") instanceof Map<?, ?> execution)
                || !"POST".equals(approved.get("httpMethod"))
                || !(allowedOrigin + operation.path()).equals(approved.get("endpoint"))
                || !MultipartFormMapping.declared(approved)
                || !Boolean.valueOf(writes).equals(execution.get("sideEffect"))
                || !Boolean.valueOf(!writes).equals(execution.get("readonly"))
                || !Boolean.valueOf(!writes).equals(execution.get("idempotent"))
                || writes && !"CONFIRM_REQUIRED".equals(approved.get("riskLevel"))) throw denied();
        if (writes
                && (!writeReceiptBound(approved)
                    || !SkillRules.APPROVAL_MODE_SINGLE_STEP.equals(SkillRules.approvalMode(approved))
                    || !(execution.get("approval") instanceof Map<?, ?> approval)
                    || !"STANDARD".equals(Objects.toString(approval.get("risk"), "STANDARD"))
                    || MultipartFormMapping.documentIntentInput(approved) == null)) throw denied();
    }

    private boolean writeReceiptBound(Map<String, Object> contract) {
        return contract.get("returnSpec") instanceof Map<?, ?> spec
                && spec.get("artifactSources") instanceof Map<?, ?> sources && sources.keySet().equals(Set.of("$.outputFileId"))
                && sources.get("$.outputFileId") instanceof Map<?, ?> declaration
                && declaration.get("retrieve") instanceof Map<?, ?> retrieval
                && "GET".equals(retrieval.get("method"))
                && (allowedOrigin + "/v1/files/{value}/download").equals(retrieval.get("url"))
                && contract.get("reconciliation") instanceof Map<?, ?> receipt
                && (allowedOrigin + "/v1/receipts/{idempotencyKey}").equals(receipt.get("endpoint"));
    }

    public String requestId(DocumentToolkitInvocation invocation) {
        var parent = AuthorityContext.current();
        return invocation.requestId(parent.delegation().subject(), parent.call().resource());
    }

    String bearer(Map<String, Object> contract, URI endpoint, String method) {
        var invocation = invocation(contract);
        if (invocation == null || allowedOrigin.isEmpty() || !allowedOrigin.equals(origin(endpoint))
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null) throw denied();
        ApprovedConnectionExecution.check(contract, endpoint.toString(), method);
        String path = endpoint.getRawPath();
        var operation = DocumentToolkitOperations.forSkill(invocation.skillCode());
        String action;
        if ("POST".equals(method) && operation.path().equals(path)) action = operation.action();
        else if (operation.writes() && "GET".equals(method) && ("/v1/receipts/" + requestId(invocation)).equals(path)) {
            action = DocumentToolkitInvocation.RECEIPT;
        } else if (operation.writes() && "GET".equals(method) && path.matches("/v1/files/f_[a-f0-9]{32}/download")) {
            action = DocumentToolkitInvocation.FETCH;
        } else throw denied();
        var configured = client.getIfAvailable();
        if (configured == null) throw denied();
        return "Bearer " + configured.forwardDocument(AuthorityContext.current(), action, invocation).value();
    }

    private static String origin(URI uri) {
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null) throw denied();
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }

    private static PlatformException denied() {
        return new PlatformException(403, "DOCUMENT_TOOLKIT_SCOPE_DENIED", "文档服务连接或调用授权不匹配");
    }
}
