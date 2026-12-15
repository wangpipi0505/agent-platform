package cn.agentplatform.monitor.api;

import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.DiagnosticImportBinding;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.monitor.application.DiagnosticConclusionService;
import cn.agentplatform.monitor.domain.DiagnosticSchemas;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@ConditionalOnProperty(name = "agent.security.mode", havingValue = "iam")
public final class DiagnosticConclusionController {
    private final DiagnosticConclusionService conclusions;
    private final ServiceRoutePolicy routes = new ServiceRoutePolicy();

    public DiagnosticConclusionController(DiagnosticConclusionService conclusions) {
        this.conclusions = conclusions;
    }

    @GetMapping("/admin/diagnostics/sources/{sourceId}/imports/{importId}/conclusion")
    public ResponseEntity<ApiResponse<DiagnosticConclusionService.View>> latest(
            @PathVariable String sourceId, @PathVariable String importId, HttpServletRequest request) {
        DiagnosticImportBinding.call(routes, request.getMethod(), request.getRequestURI(), request.getParameterMap());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(conclusions.latest(sourceId, importId)));
    }

    @PutMapping(value = "/admin/diagnostics/sources/{sourceId}/imports/{importId}/conclusion", consumes = "application/json")
    public ResponseEntity<ApiResponse<DiagnosticConclusionService.View>> write(
            @PathVariable String sourceId, @PathVariable String importId, HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > DiagnosticImportBinding.MAX_CONCLUSION_BYTES) throw limit();
        byte[] bytes = request.getInputStream().readNBytes(DiagnosticImportBinding.MAX_CONCLUSION_BYTES + 1);
        if (bytes.length > DiagnosticImportBinding.MAX_CONCLUSION_BYTES) throw limit();
        var body = DiagnosticSchemas.conclusionRequest(bytes);
        DiagnosticImportBinding.call(routes, request.getMethod(), request.getRequestURI(),
                request.getParameterMap(), body);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(conclusions.write(sourceId, importId, body)));
    }

    @GetMapping("/admin/diagnostics/sources/{sourceId}/imports/{importId}/conclusion/exports/{revision}")
    public ResponseEntity<byte[]> export(@PathVariable String sourceId, @PathVariable String importId,
                                         @PathVariable int revision, HttpServletRequest request) {
        DiagnosticImportBinding.call(routes, request.getMethod(), request.getRequestURI(), request.getParameterMap());
        var export = conclusions.export(sourceId, importId, revision);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(export.filename()).build().toString())
                .header("X-Diagnostic-Archive-Sha256", export.archiveSha256()).body(export.bytes());
    }

    private static PlatformException limit() {
        return new PlatformException(413, "DIAGNOSTIC_CONCLUSION_TOO_LARGE", "诊断结论请求超过大小限制");
    }
}
