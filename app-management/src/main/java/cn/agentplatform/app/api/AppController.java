package cn.agentplatform.app.api;

import cn.agentplatform.app.application.*;
import cn.agentplatform.common.*;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.AuthorityProperties;
import cn.agentplatform.common.authority.EvaluationCandidateBinding;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
public class AppController {
    private final AppService apps;
    private final TemplateService templates;
    private final AuthorityProperties authorityProperties;
    private final PlatformAccessService platformAccess;

    public AppController(AppService apps, TemplateService templates, AuthorityProperties authorityProperties) {
        this(apps, templates, authorityProperties, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AppController(AppService apps, TemplateService templates, AuthorityProperties authorityProperties,
                         PlatformAccessService platformAccess) {
        this.apps = apps;
        this.templates = templates;
        this.authorityProperties = Objects.requireNonNull(authorityProperties);
        this.platformAccess = platformAccess;
    }

    private void edit() {
        require(PlatformAccessService.BUILD, null);
    }

    private boolean iam() {
        return "iam".equals(authorityProperties.mode());
    }

    private PlatformAccessService access() {
        if (platformAccess == null) {
            throw AppService.error(403, "PLATFORM_CAPABILITY_DENIED", "平台授权服务不可用");
        }
        return platformAccess;
    }

    private void require(String capability, String code) {
        if (iam()) {
            access().require(Actor.current(), capability, code);
        } else if (!PlatformAccessService.VIEW.equals(capability)) {
            Actor.current().requireRole("EDITOR");
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private HostVersionReports hostVersionReports;

    @GetMapping("/admin/apps/{code}/host-reports")
    public Object hostReports(@PathVariable String code) {
        require(PlatformAccessService.BUILD, code);
        return ApiResponse.ok(hostVersionReports.list(Actor.current(), code));
    }

    @GetMapping("/admin/apps")
    public Object list(@RequestParam Map<String, String> filters) {
        if (iam()) {
            return ApiResponse.ok(apps.list(filters, access().scope(Actor.current(), PlatformAccessService.VIEW)));
        }
        return ApiResponse.ok(apps.list(filters));
    }

    @PostMapping("/admin/apps")
    public Object create(@RequestBody Map<String, Object> b) {
        edit();
        return ApiResponse.ok(apps.create(b));
    }

    @PostMapping("/admin/apps/{code}/copy")
    public Object copy(@PathVariable String code, @RequestBody Map<String, Object> b) {
        edit();
        require(PlatformAccessService.VIEW, code);
        return ApiResponse.ok(apps.copy(code, b));
    }

    @GetMapping("/admin/apps/{code}/lifecycle-logs")
    public Object lifecycleLogs(@PathVariable String code) {
        require(PlatformAccessService.VIEW, code);
        return ApiResponse.ok(apps.lifecycleLogs(code));
    }

    @GetMapping("/admin/apps/{code}")
    public Object get(@PathVariable String code) {
        require(PlatformAccessService.VIEW, code);
        return ApiResponse.ok(apps.get(code));
    }

    /** 只读最近pin观测，沿相邻GET的身份边界；租户与应用存在性由现有服务统一校验。 */
    @GetMapping("/admin/apps/{code}/pin-status")
    public Object pinStatus(@PathVariable String code) {
        require(PlatformAccessService.VIEW, code);
        return ApiResponse.ok(apps.pinStatus(code));
    }

    @PutMapping("/admin/apps/{code}")
    public Object metadata(@PathVariable String code, @RequestBody Map<String, Object> b) {
        require(PlatformAccessService.BUILD, code);
        return ApiResponse.ok(apps.metadata(code, b));
    }

    @DeleteMapping("/admin/apps/{code}")
    public Object delete(@PathVariable String code) {
        require(PlatformAccessService.BUILD, code);
        apps.delete(code);
        return ApiResponse.ok(Map.of("deleted", true));
    }

    @PutMapping("/admin/apps/{code}/config")
    public Object config(@PathVariable String code, @RequestBody Map<String, Object> b) {
        require(PlatformAccessService.BUILD, code);
        return ApiResponse.ok(apps.save(code, b, false));
    }

    @PostMapping("/admin/apps/{code}/draft/builtin-skill-refs")
    public Object builtinSkillRefs(@PathVariable String code, @RequestBody Map<String, Object> request) {
        require(PlatformAccessService.BUILD, code);
        return ApiResponse.ok(apps.builtinSkillRefs(code, request));
    }

    @GetMapping("/admin/flows/{code}")
    public Object flow(@PathVariable String code) {
        require(PlatformAccessService.VIEW, code);
        return ApiResponse.ok(apps.get(code));
    }

    @PutMapping("/admin/flows/{code}")
    public Object flowSave(@PathVariable String code, @RequestBody Map<String, Object> b) {
        require(PlatformAccessService.BUILD, code);
        return ApiResponse.ok(apps.save(code, b, true));
    }

    @GetMapping("/admin/apps/{code}/versions")
    public Object versions(@PathVariable String code) {
        require(PlatformAccessService.VIEW, code);
        return ApiResponse.ok(apps.versions(code));
    }

    @PostMapping("/admin/apps/{code}/versions/{versionNo}/restore")
    public Object restoreVersion(@PathVariable String code, @PathVariable int versionNo,
            @RequestBody Map<String, Object> body) {
        require(PlatformAccessService.BUILD, code);
        return ApiResponse.ok(apps.restoreVersion(code, versionNo, body));
    }

    @GetMapping("/admin/apps/{code}/versions/diff")
    public Object versionDiff(
            @PathVariable String code, @RequestParam int fromVersion, @RequestParam int toVersion) {
        require(PlatformAccessService.VIEW, code);
        return ApiResponse.ok(apps.versionDiff(code, fromVersion, toVersion));
    }

    @GetMapping("/admin/apps/{code}/versions/{versionNo}")
    public Object adminVersion(@PathVariable String code, @PathVariable int versionNo) {
        require(PlatformAccessService.VIEW, code);
        apps.get(code);
        return ApiResponse.ok(apps.version(code, versionNo));
    }

    @GetMapping("/v1/apps/{code}/input-schema")
    public Object inputSchema(
            @PathVariable String code, @RequestParam(required = false) Integer versionNo) {
        return ApiResponse.ok(apps.publishedInputs(code, versionNo));
    }

    @PostMapping(EvaluationCandidateBinding.REFREEZE_TEMPLATE)
    public Object refreeze(@PathVariable String code, @RequestBody Map<String, Object> request) {
        var actor = Actor.current();
        if (iam()) {
            EvaluationCandidateBinding.requirePublication(code, "gateway", "app", EvaluationCandidateBinding.REFREEZE_ACTION);
            access().require(actor, PlatformAccessService.GRANT, null);
            access().require(actor, PlatformAccessService.PUBLISH, code);
        } else {
            actor.requireRole("ADMIN");
        }
        return ApiResponse.ok(apps.refreeze(code, request));
    }

    @PostMapping("/admin/apps/{code}/publish/precheck")
    public Object precheck(@PathVariable String code) {
        require(PlatformAccessService.PUBLISH, code);
        if (iam()) {
            EvaluationCandidateBinding.requirePublication(code, "gateway", "app",
                    EvaluationCandidateBinding.PRECHECK_ACTION);
        }
        return ApiResponse.ok(apps.precheck(code));
    }

    @GetMapping("/admin/apps/{code}/publish/operation")
    public Object publicationOperation(@PathVariable String code, @RequestParam String requestNo) {
        require(PlatformAccessService.PUBLISH, code);
        return ApiResponse.ok(apps.publicationOperation(code, requestNo));
    }

    @PostMapping("/admin/apps/{code}/publish/commit")
    public Object commit(@PathVariable String code, @RequestBody Map<String, Object> b) {
        require(PlatformAccessService.PUBLISH, code);
        if (iam()) {
            access().require(Actor.current(), cn.agentplatform.app.application.ReleaseGate.CAPABILITY, code);
            EvaluationCandidateBinding.requirePublication(code, "gateway", "app",
                    EvaluationCandidateBinding.COMMIT_ACTION);
        }
        return ApiResponse.ok(apps.commit(code, b));
    }

    @PostMapping("/admin/apps/{code}/{action:disable|enable|archive|rollback}")
    public Object lifecycle(
            @PathVariable String code,
            @PathVariable String action,
            @RequestBody(required = false) Map<String, Object> b) {
        require(PlatformAccessService.PUBLISH, code);
        if ("rollback".equals(action) && iam()) access().require(Actor.current(), ReleaseGate.CAPABILITY, code);
        return ApiResponse.ok(apps.lifecycle(code, action, b == null ? Map.of() : b));
    }

    @GetMapping("/internal/apps/{code}/candidate")
    public Object candidate(
            @PathVariable String code,
            @RequestParam long draftRev,
            @RequestParam String candidateSha256) {
        if ("iam".equals(authorityProperties.mode())) {
            var current = AuthorityContext.current();
            if (!"app.candidate.read".equals(current.call().action()) || current.operation() == null
                    || !"PORTAL".equals(current.operation().originKind())) {
                throw AppService.error(403, "SYS-AUTH-403", "当前授权不能读取评测候选");
            }
            var resource = EvaluationCandidateBinding.of(code, draftRev, candidateSha256);
            var authorized = AuthorityContext.requireFor(current.actor(), resource);
            access().require(authorized.actor(), PlatformAccessService.BUILD, code);
        }
        return ApiResponse.ok(apps.frozenCandidate(code, draftRev, candidateSha256));
    }

    @GetMapping("/internal/evaluations/access/{code}")
    public Object evaluationAccess(@PathVariable String code, @RequestParam long draftRev,
                                   @RequestParam String candidateSha256) {
        var resource = EvaluationCandidateBinding.of(code, draftRev, candidateSha256);
        var verified = EvaluationCandidateBinding.requirePortal("monitor", "app", "app.evaluation.access", resource);
        access().require(verified.actor(), PlatformAccessService.BUILD, code);
        return ApiResponse.ok(Map.of("allowed", true));
    }

    @GetMapping("/internal/apps/{code}/versions/{version}")
    public Object version(@PathVariable String code, @PathVariable int version) {
        var app = apps.get(code);
        if (Set.of("DISABLED", "ARCHIVED").contains(app.get("status"))
                || app.get("currentVersionNo") == null)
            throw AppService.error(409, "APP_UNAVAILABLE", "应用未发布或已停用，不能新建运行");
        return ApiResponse.ok(apps.version(code, version));
    }

    @GetMapping("/internal/apps/{code}/snapshot")
    public Object snapshot(
            @PathVariable String code, @RequestParam(defaultValue = "false") boolean draft) {
        if (!draft) return ApiResponse.ok(apps.published(code));
        var a = apps.get(code);
        return ApiResponse.ok(
                apps.frozenCandidate(
                        code,
                        ((Number) a.get("draftRev")).longValue(),
                        a.get("candidateSha256").toString()));
    }

    @GetMapping("/internal/apps/{code}/published")
    public Object published(@PathVariable String code) {
        // Deployment input is validated by common security. A missing frame in IAM must fail;
        // other draft/history handlers remain separate capabilities under the global IAM gate.
        return ApiResponse.ok(switch (Objects.toString(authorityProperties.mode(), "")) {
            case "iam" -> apps.publishedAuthorized(code);
            case "dev-hmac", "test" -> apps.published(code);
            default -> throw AppService.error(403, "SECURITY_MODE_INVALID", "安全模式未正确配置");
        });
    }

    @GetMapping("/internal/skills/{code}/references")
    public Object skillReferences(@PathVariable String code) {
        return ApiResponse.ok(apps.references(code));
    }

    @GetMapping("/admin/classifications")
    public Object classifications() {
        if (iam()) {
            var scope = access().scope(Actor.current(), PlatformAccessService.VIEW);
            if (!scope.all() && scope.codes().isEmpty())
                throw AppService.error(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许此操作");
            if (!scope.all()) return ApiResponse.ok(templates.applicationClassifications(scope.codes()));
        }
        return ApiResponse.ok(templates.classifications());
    }

    @PostMapping("/admin/classifications")
    public Object classification(@RequestBody Map<String, Object> b) {
        edit();
        return ApiResponse.ok(templates.classification(b));
    }

    @GetMapping("/internal/prompt-templates/{code}/versions/{version}")
    public Object templateVersion(@PathVariable String code, @PathVariable int version) {
        var v = templates.version(code, version);
        if (!"PUBLISHED".equals(v.get("status")))
            throw AppService.error(409, "TEMPLATE_UNPUBLISHED", "模板版本未发布");
        return ApiResponse.ok(v);
    }

    @GetMapping("/admin/prompt-templates")
    public Object templateList() {
        require(PlatformAccessService.VIEW, null);
        return ApiResponse.ok(templates.list());
    }

    @PostMapping("/admin/prompt-templates")
    public Object templateCreate(@RequestBody Map<String, Object> b) {
        edit();
        return ApiResponse.ok(templates.create(b));
    }

    @PutMapping("/admin/prompt-templates/{code}")
    public Object templateRevise(@PathVariable String code, @RequestBody Map<String, Object> b) {
        edit();
        return ApiResponse.ok(templates.revise(code, b));
    }

    @GetMapping("/admin/prompt-templates/{code}/versions")
    public Object templateVersions(@PathVariable String code) {
        require(PlatformAccessService.VIEW, null);
        return ApiResponse.ok(templates.versions(code));
    }

    @PostMapping("/admin/prompt-templates/{code}/versions/{version}/publish")
    public Object templatePublish(@PathVariable String code, @PathVariable int version) {
        edit();
        return ApiResponse.ok(templates.publish(code, version));
    }

    @PostMapping("/admin/prompt-templates/{code}/versions/{version}/render")
    public Object templateRender(
            @PathVariable String code,
            @PathVariable int version,
            @RequestBody Map<String, Object> b) {
        edit();
        return ApiResponse.ok(templates.render(code, version, b));
    }
}
