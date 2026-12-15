package cn.agentplatform.app.api;

import cn.agentplatform.app.application.BundleExportService;
import cn.agentplatform.app.application.PlatformAccessService;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityProperties;
import cn.agentplatform.common.authority.BundleExportBinding;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BundleExportController {
    private final BundleExportService exports;
    private final PlatformAccessService access;
    private final AuthorityProperties authority;
    private final boolean enabled;

    public BundleExportController(BundleExportService exports, PlatformAccessService access, AuthorityProperties authority,
                                  @Value("${agent.bundle.enabled:false}") boolean enabled) {
        this.exports = exports;
        this.access = access;
        this.authority = authority;
        this.enabled = enabled;
    }

    public record ExportRequest(String profile) {}

    @PostMapping("/admin/apps/{code}/versions/{versionNo}/bundles")
    public Object export(@PathVariable String code, @PathVariable int versionNo, @RequestParam String candidateSha256,
                         @RequestBody(required = false) ExportRequest request) {
        var actor = permit(code, versionNo, candidateSha256, BundleExportBinding.EXPORT_ACTION);
        String profile = request == null || request.profile() == null ? "lite" : request.profile();
        return ApiResponse.ok(exports.create(actor, code, versionNo, candidateSha256, profile));
    }

    @GetMapping("/admin/apps/{code}/versions/{versionNo}/bundles/{releaseDigest}/{filename}")
    public ResponseEntity<FileSystemResource> download(@PathVariable String code, @PathVariable int versionNo,
            @PathVariable String releaseDigest, @PathVariable String filename, @RequestParam String candidateSha256) {
        var actor = permit(code, versionNo, candidateSha256, BundleExportBinding.DOWNLOAD_ACTION);
        var path = exports.download(actor, code, versionNo, candidateSha256, releaseDigest, filename);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(new FileSystemResource(path));
    }

    private Actor permit(String code, int version, String candidate, String action) {
        if (!enabled) throw new PlatformException(404, "BUNDLE_EXPORT_DISABLED", "当前部署未启用离线导出");
        if (!"iam".equals(authority.mode()))
            throw new PlatformException(403, "BUNDLE_EXPORT_AUTHORITY", "离线导出和下载要求正式平台授权");
        var verified = BundleExportBinding.require("gateway", "app", action, code, version, candidate);
        access.require(verified.actor(), PlatformAccessService.PUBLISH, code);
        return verified.actor();
    }
}
