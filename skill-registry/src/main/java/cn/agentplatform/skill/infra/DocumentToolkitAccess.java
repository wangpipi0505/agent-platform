package cn.agentplatform.skill.infra;

import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.DocumentToolkitInvocation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public final class DocumentToolkitAccess {
    public static final String DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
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
        return DocumentToolkitInvocation.DOCX_READ.equals(code) || DocumentToolkitInvocation.DOCX_WRITE.equals(code);
    }

    static DocumentToolkitInvocation invocation(Map<String, Object> contract) {
        return contract.get(RUNTIME_KEY) instanceof DocumentToolkitInvocation value ? value : null;
    }

    Map<String, Object> bind(Map<String, Object> approved, DocumentToolkitInvocation invocation) {
        if (!(approved.get(ApprovedConnectionExecution.KEY) instanceof ApprovedConnectionExecution connection)
                || !"doc-toolkit".equals(connection.bindingId()) || !"HTTP_SYNC".equals(connection.protocol())
                || !"NONE".equals(connection.authKind()) || !allowedOrigin.equals(origin(URI.create(connection.baseEndpoint())))) {
            throw denied();
        }
        boolean writes = DocumentToolkitInvocation.DOCX_WRITE.equals(invocation.skillCode());
        if (!(approved.get("execution") instanceof Map<?, ?> execution)
                || !"POST".equals(approved.get("httpMethod"))
                || !(allowedOrigin + (writes ? "/v1/docx/write" : "/v1/docx/read")).equals(approved.get("endpoint"))
                || !Boolean.valueOf(writes).equals(execution.get("sideEffect"))
                || !Boolean.valueOf(!writes).equals(execution.get("readonly"))
                || !Boolean.valueOf(!writes).equals(execution.get("idempotent"))
                || writes && !"CONFIRM_REQUIRED".equals(approved.get("riskLevel"))) throw denied();
        if (writes
                && (!(approved.get("returnSpec") instanceof Map<?, ?> spec)
                    || !(spec.get("artifactSources") instanceof Map<?, ?> sources)
                    || !sources.keySet().equals(java.util.Set.of("$.outputFileId")))) throw denied();
        var contract = new LinkedHashMap<>(approved);
        contract.put(RUNTIME_KEY, invocation);
        return Collections.unmodifiableMap(contract);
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
        String action;
        if ("POST".equals(method) && "/v1/docx/read".equals(path)) action = DocumentToolkitInvocation.READ;
        else if ("POST".equals(method) && "/v1/docx/write".equals(path)) action = DocumentToolkitInvocation.WRITE;
        else if ("GET".equals(method) && ("/v1/receipts/" + requestId(invocation)).equals(path)) {
            action = DocumentToolkitInvocation.RECEIPT;
        } else if ("GET".equals(method) && path.matches("/v1/files/[A-Za-z0-9_-]{1,128}/download")) {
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
