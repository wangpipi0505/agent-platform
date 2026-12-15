package cn.agentplatform.engine.api;

import cn.agentplatform.common.*;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.PortalRuntimeRoutes;
import cn.agentplatform.common.authority.ResourceBinding;
import cn.agentplatform.engine.application.ApprovalService;
import cn.agentplatform.engine.application.ConfirmationCenterService;
import cn.agentplatform.engine.infra.PortalRuntimeAccess;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

/**
 * B4-1（台账 §7.5）：确认中心待办角标端点（接口稿 §5.7）。网关/authority 登记照 S2-1
 * 目录行方式（admin-common agent-service-authority.json）；读取角色与四类口径见
 * {@link ConfirmationCenterService}。
 */
@RestController
public class ConfirmationCenterController {

    private final ConfirmationCenterService confirmationCenter;
    private ApprovalService approvals;
    private PortalRuntimeAccess runtime;

    public ConfirmationCenterController(ConfirmationCenterService confirmationCenter) {
        this.confirmationCenter = confirmationCenter;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void runtime(PortalRuntimeAccess access) {
        this.runtime = access;
    }

    @Autowired(required = false)
    void documentApprovals(ApprovalService approvals) {
        this.approvals = approvals;
    }

    /** GET /admin/confirmation-center/counts?appCode=：四类未分页总数+total=Σ。 */
    @GetMapping("/admin/confirmation-center/counts")
    public Object counts(@RequestParam(value = "appCode", required = false) String appCode) {
        return ApiResponse.ok(confirmationCenter.counts(appCode, Actor.current(),
                runtime == null ? null : runtime.current()));
    }

    @GetMapping("/admin/confirmation-center/document-writes")
    public Object documentWrites(@RequestParam String appCode) {
        var grant = documentGrant(PortalRuntimeRoutes.documentWriteListResource(appCode),
                "proxy.engine.get.ConfirmationCenterController.documentWrites");
        return ApiResponse.ok(approvals.documentWrites(appCode, Actor.current(), grant));
    }

    @PostMapping("/admin/confirmation-center/document-writes/{runId}/{nodeId}")
    public Object decideDocumentWrite(@RequestParam String appCode, @PathVariable String runId,
            @PathVariable long nodeId, @RequestBody JsonNode request) {
        var grant = documentGrant(PortalRuntimeRoutes.documentWriteDecisionResource(appCode, runId, nodeId),
                "proxy.engine.post.ConfirmationCenterController.decideDocumentWrite");
        return ApiResponse.ok(approvals.decideDocumentWrite(appCode, runId, nodeId, request, grant,
                AuthorityContext.currentRetained()));
    }

    private PortalRuntimeAccess.Grant documentGrant(ResourceBinding expected, String action) {
        if (runtime == null || approvals == null)
            throw new PlatformException(403, "APPROVAL_ROLE_REQUIRED", "文档写入审核需要门户应用授权");
        var current = AuthorityContext.current();
        if (!"engine".equals(current.call().target()) || !action.equals(current.call().action())
                || !expected.equals(current.call().resource()) || !expected.equals(current.operation().resource()))
            throw new PlatformException(403, "DOCUMENT_WRITE_RESOURCE_DENIED", "文档写入审核资源不匹配");
        return runtime.current();
    }
}
