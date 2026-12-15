package cn.agentplatform.skill.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.DocumentToolkitPreview;
import cn.agentplatform.skill.domain.SkillRules;
import cn.agentplatform.skill.infra.DocumentToolkitPreviewHttp;
import cn.agentplatform.skill.infra.SkillAdapters;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Obtains same-draft connection evidence without an Engine run or a document write intent. */
@Component
public final class DocumentDraftConnection {
    private final ApprovedConnectionResolver connections;
    private final DocumentToolkitPreviewHttp previewHttp;
    private final String environment;
    private final int profileRevision;
    private final int bindingRevision;

    public DocumentDraftConnection(ApprovedConnectionResolver connections, DocumentToolkitPreviewHttp previewHttp,
                                   @Value("${agent.document-toolkit.preview.environment:}") String environment,
                                   @Value("${agent.document-toolkit.preview.profile-rev:0}") int profileRevision,
                                   @Value("${agent.document-toolkit.preview.binding-rev:0}") int bindingRevision) {
        this.connections = connections;
        this.previewHttp = previewHttp;
        this.environment = environment;
        this.profileRevision = profileRevision;
        this.bindingRevision = bindingRevision;
    }

    Map<String, Object> test(Map<String, Object> candidate, Map<String, Object> body) {
        if (!"DRAFT".equals(candidate.get("status")))
            throw new PlatformException(409, "DOCUMENT_PREVIEW_DRAFT_REQUIRED", "文档预检需要当前精确草稿");
        if (!Set.of("inputs", "requestId").containsAll(body.keySet())
                || !(body.get("requestId") instanceof String requestId) || requestId.isBlank() || requestId.length() > 128
                || !(body.get("inputs") instanceof Map<?, ?>)) throw invalid();
        String digest = Digest.sha256(Json.canonical(candidate.get("definition")));
        if (!digest.equals(candidate.get("sha256")))
            throw new PlatformException(409, "DOCUMENT_PREVIEW_DRAFT_CHANGED", "文档预检合同摘要不一致");
        var preview = new DocumentToolkitPreview(SkillCatalog.text(candidate, "code"),
                SkillCatalog.number(candidate, "skillVersionId"), "sha256:" + digest);
        var binding = binding(candidate, preview);
        var arguments = SkillCatalog.object(body.get("inputs"));
        Map<String, Object> inputs;
        try {
            SkillRules.validate(candidate.get("inputSchema"), arguments);
            inputs = SkillRules.guard(Actor.current(), SkillCatalog.object(candidate.get("guard")), arguments);
            SkillRules.validate(candidate.get("inputSchema"), inputs);
        } catch (IllegalArgumentException rejected) {
            throw invalid();
        }
        var approved = connections.previewContract(candidate, binding, preview);
        if (!java.util.Objects.equals(candidate.get("endpoint"), approved.get("endpoint")))
            throw new PlatformException(409, "DOCUMENT_TOOLKIT_BINDING_CHANGED", "草稿入口与精确批准连接不一致");
        try {
            String previewId = previewHttp.test(approved, inputs, preview);
            return Map.of("previewId", previewId, "status", "SUCCEEDED", "action", "PREVIEW",
                    "operation", preview.operation(), "binding", binding);
        } catch (SkillAdapters.Failure rejected) {
            throw invalid();
        }
    }

    private Map<String, Object> binding(Map<String, Object> candidate, DocumentToolkitPreview preview) {
        var declared = candidate.containsKey("bindingRefs")
                ? ApprovedConnectionResolver.freezeDocumentBinding(candidate.get("bindingRefs"), preview.skillCode()) : null;
        if (candidate.get("executionBindingRefs") instanceof List<?> refs && !refs.isEmpty()) {
            if (refs.size() != 1 || !(refs.getFirst() instanceof Map<?, ?>)) throw invalid();
            var selected = SkillCatalog.object(refs.getFirst());
            if (!"doc-toolkit".equals(selected.get("profileId")) || !"doc-toolkit".equals(selected.get("bindingId"))
                    || !("docx." + preview.operation()).equals(selected.get("operation"))) throw invalid();
            if (declared != null && !Json.canonical(selected).equals(Json.canonical(declared)))
                throw new PlatformException(409, "DOCUMENT_TOOLKIT_BINDING_CHANGED", "草稿精确连接与原导入回执不一致");
            return selected;
        }
        if (declared != null) return declared;
        if (!environment.matches("[a-z][a-z0-9-]{0,31}") || profileRevision < 1 || bindingRevision < 1)
            throw new PlatformException(503, "DOCUMENT_PREVIEW_BINDING_REQUIRED", "部署方尚未固定文档预检的已批准连接");
        return Map.of("profileId", "doc-toolkit", "profileRev", profileRevision,
                "bindingId", "doc-toolkit", "bindingRev", bindingRevision,
                "environment", environment, "operation", "docx." + preview.operation());
    }

    private static PlatformException invalid() {
        return new PlatformException(400, "DOCUMENT_PREVIEW_INPUT_INVALID", "文档预检输入不符合当前草稿");
    }
}
