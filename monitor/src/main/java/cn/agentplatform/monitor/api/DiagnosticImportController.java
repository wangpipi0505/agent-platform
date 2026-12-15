package cn.agentplatform.monitor.api;

import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.authority.DiagnosticImportBinding;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.monitor.application.DiagnosticImportService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@ConditionalOnProperty(name = "agent.security.mode", havingValue = "iam")
public final class DiagnosticImportController {
    private final DiagnosticImportService imports;
    private final ServiceRoutePolicy routes = new ServiceRoutePolicy();

    public DiagnosticImportController(DiagnosticImportService imports) {
        this.imports = imports;
    }

    @PostMapping(value = "/admin/diagnostics/sources/{sourceId}/imports", consumes = "application/zip")
    public ResponseEntity<ApiResponse<DiagnosticImportService.Receipt>> upload(
            @PathVariable String sourceId, HttpServletRequest request) throws IOException {
        DiagnosticImportBinding.call(routes, request.getMethod(), request.getRequestURI(), request.getParameterMap());
        var receipt = imports.create(sourceId, request.getParameter("archiveSha256"),
                "true".equals(request.getParameter("confirmUnsigned")),
                request.getContentLengthLong(), request.getInputStream());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt));
    }

    @GetMapping("/admin/diagnostics/sources/{sourceId}/imports/{importId}")
    public ResponseEntity<ApiResponse<DiagnosticImportService.Detail>> detail(
            @PathVariable String sourceId, @PathVariable String importId, HttpServletRequest request) {
        DiagnosticImportBinding.call(routes, request.getMethod(), request.getRequestURI(), request.getParameterMap());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(imports.detail(sourceId, importId)));
    }
}
