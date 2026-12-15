package cn.agentplatform.skill.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import cn.agentplatform.common.authority.ResourceBinding;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.skill.application.BuiltinSkillCatalog;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.regex.Pattern;

@RestController
public final class BuiltinSkillController {
    private static final String ACTION_PREFIX = "proxy.skill.";
    public static final String READ_ACTION = "skill.builtin.read";

    private final BuiltinSkillCatalog catalog;
    private final boolean iam;

    public BuiltinSkillController(BuiltinSkillCatalog catalog, @Value("${agent.security.mode:}") String mode) {
        this.catalog = catalog;
        this.iam = "iam".equals(mode);
    }

    @GetMapping(value = "/internal/skills/builtin", params = "appCode")
    public Object internal(@RequestParam String appCode) {
        var actor = Actor.current();
        if (iam) {
            var current = AuthorityContext.current();
            if (!"skill".equals(current.call().target()) || !READ_ACTION.equals(current.call().action())
                    || !"PORTAL".equals(current.operation().originKind())
                    || !permitsApplication(actor, current.caller(), current.call().resource(), appCode))
                throw denied();
        } else if (!actor.roles().contains("SERVICE")) {
            throw denied();
        }
        return ApiResponse.ok(catalog.forApplication(actor, appCode));
    }

    @GetMapping("/admin/builtin-skills")
    public Object list(HttpServletRequest request) {
        return ApiResponse.ok(catalog.list(admin(request, "get.BuiltinSkillController.list")));
    }

    @PutMapping("/admin/builtin-skills/pilot")
    public Object enroll(HttpServletRequest request, @RequestBody JsonNode body) {
        var actor = admin(request, "put.BuiltinSkillController.enroll");
        return ApiResponse.ok(catalog.enroll(actor, command(body, BuiltinSkillCatalog.Enroll.class)));
    }

    @PutMapping("/admin/builtin-skills/{skillCode}")
    public Object replace(HttpServletRequest request, @PathVariable String skillCode, @RequestBody JsonNode body) {
        var actor = admin(request, "put.BuiltinSkillController.replace");
        return ApiResponse.ok(catalog.replace(actor, skillCode, command(body, BuiltinSkillCatalog.VersionChange.class)));
    }

    @PostMapping("/admin/builtin-skills/{skillCode}/emergency")
    public Object emergency(HttpServletRequest request, @PathVariable String skillCode, @RequestBody JsonNode body) {
        var actor = admin(request, "post.BuiltinSkillController.emergency");
        return ApiResponse.ok(catalog.emergency(actor, skillCode, command(body, BuiltinSkillCatalog.Emergency.class)));
    }

    private Actor admin(HttpServletRequest request, String action) {
        var actor = Actor.current();
        actor.requireRole("ADMIN");
        if (iam) {
            var current = AuthorityContext.current();
            // PlatformBuild authorization projects ADMIN only for a currently tenant-wide ADMIN.
            // The explicit route check also prevents falling back to an unscoped legacy-role projection.
            if (!PlatformBuildRoutes.serves("skill", request.getMethod(), request.getRequestURI())
                    || !"gateway".equals(current.caller()) || !"skill".equals(current.call().target())
                    || !(ACTION_PREFIX + action).equals(current.call().action())
                    || !"PORTAL".equals(current.operation().originKind())
                    || !platformRoot(actor).equals(current.call().resource())) throw denied();
        }
        return actor;
    }

    static boolean permitsApplication(Actor actor, String caller, ResourceBinding resource, String appCode) {
        if ("app".equals(caller)) {
            // App verifies draft edit scope before issuing the service call. The directory
            // lookup further limits access to the exact enrolled tenant and app.
            return platformRoot(actor).equals(resource);
        }
        return "engine".equals(caller) && resource != null && "app-version".equals(resource.kind())
                && appCode != null && resource.id().matches(Pattern.quote(appCode) + "@[1-9][0-9]{0,9}");
    }

    private static ResourceBinding platformRoot(Actor actor) {
        return PlatformBuildRoutes.resource(new SubjectKey(actor.tenantId(), actor.principalId()));
    }

    private static <T> T command(JsonNode body, Class<T> type) {
        if (body == null || !body.isObject())
            throw new PlatformException(400, "INVALID_BUILTIN_SKILL_REQUEST", "内置技能目录参数无效");
        return Json.read(body.toString(), type);
    }

    private static PlatformException denied() {
        return new PlatformException(403, "AUTHORITY_RESOURCE_MISMATCH", "内置技能目录的服务授权范围不符");
    }
}
