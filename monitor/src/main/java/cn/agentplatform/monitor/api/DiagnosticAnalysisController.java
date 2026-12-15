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
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "agent.security.mode", havingValue = "iam")
public final class DiagnosticAnalysisController {
    private final DiagnosticImportService imports;
    private final ServiceRoutePolicy routes = new ServiceRoutePolicy();

    public DiagnosticAnalysisController(DiagnosticImportService imports) {
        this.imports = imports;
    }

    @GetMapping("/admin/diagnostics/sources/{sourceId}/imports/{importId}/analysis")
    public ResponseEntity<ApiResponse<DiagnosticImportService.Analysis>> analysis(
            @PathVariable String sourceId, @PathVariable String importId, HttpServletRequest request) {
        DiagnosticImportBinding.call(routes, request.getMethod(), request.getRequestURI(), request.getParameterMap());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(imports.analysis(sourceId, importId)));
    }
}
