package cn.agentplatform.app.api;

import cn.agentplatform.app.application.ConnectionGrants;
import cn.agentplatform.app.application.ConnectionProfiles;
import cn.agentplatform.app.application.PlatformAccessService;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;

import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * ADMIN 连接档案目录（INT-02）。契约见 contracts/configuration-profile.md §2。
 *
 * 鉴权放在最前：这些接口决定"Agent 能连到哪个系统、以什么身份、用哪些操作"，任何一条被普通用户读到
 * 都等于泄露拓扑，因此四个动作统一要求 ADMIN，且不提供任何匿名或集成票据入口。
 * 修订一旦生成不可修改，只能追加 profile_rev+1，因此这里没有 PUT/PATCH。
 */
@RestController
@RequestMapping("/admin/connection-profiles")
public class ConnectionProfileController {

    private final ConnectionProfiles profiles;
    private final ConnectionGrants grants;
    private final PlatformAccessService access;

    public ConnectionProfileController(ConnectionProfiles profiles, ConnectionGrants grants, PlatformAccessService access) {
        this.profiles = profiles;
        this.grants = grants;
        this.access = access;
    }

    /** requireRole("ADMIN")：非 ADMIN 一律 403，早于任何 JSON 校验。 */
    private void admin() {
        Actor.current().requireRole("ADMIN");
    }

    @GetMapping
    public Object list() {
        admin();
        return ApiResponse.ok(profiles.list());
    }

    @PostMapping
    public Object create(@RequestBody Map<String, Object> body) {
        access.requireConnectionProfileWrite(Actor.current(), "/admin/connection-profiles");
        return ApiResponse.ok(profiles.create(body));
    }

    @GetMapping("/{profileId}")
    public Object get(@PathVariable String profileId) {
        admin();
        return ApiResponse.ok(profiles.get(profileId));
    }

    @PostMapping("/{profileId}/versions")
    public Object revise(@PathVariable String profileId, @RequestBody Map<String, Object> body) {
        admin();
        return ApiResponse.ok(profiles.revise(profileId, body));
    }

    @PostMapping("/{profileId}/approve")
    public Object approve(@PathVariable String profileId, @RequestBody Map<String, Object> body) {
        access.requireConnectionProfileWrite(Actor.current(), "/admin/connection-profiles/{profileId}/approve");
        return ApiResponse.ok(profiles.approve(profileId, body));
    }

    @PostMapping("/{profileId}/disable")
    public Object disable(@PathVariable String profileId, @RequestBody Map<String, Object> body) {
        access.requireConnectionProfileWrite(Actor.current(), "/admin/connection-profiles/{profileId}/disable");
        return ApiResponse.ok(profiles.disable(profileId, body));
    }

    // ------------------------------------------------------------ 授权（批准 ≠ 授权）

    @GetMapping("/{profileId}/versions/{profileRev}/grants")
    public Object grantList(@PathVariable String profileId, @PathVariable int profileRev) {
        admin();
        return ApiResponse.ok(grants.list(profileId, profileRev));
    }

    @PostMapping("/{profileId}/versions/{profileRev}/grants")
    public Object grantOne(@PathVariable String profileId, @PathVariable int profileRev,
            @RequestBody Map<String, Object> body) {
        access.requireConnectionProfileWrite(Actor.current(), "/admin/connection-profiles/{profileId}/versions/{profileRev}/grants");
        return ApiResponse.ok(grants.grant(profileId, profileRev, body));
    }

    @PostMapping("/{profileId}/versions/{profileRev}/grants/{grantId}/revoke")
    public Object revokeGrant(@PathVariable String profileId, @PathVariable int profileRev,
            @PathVariable long grantId, @RequestBody(required = false) Map<String, Object> body) {
        access.requireConnectionProfileWrite(Actor.current(),
                "/admin/connection-profiles/{profileId}/versions/{profileRev}/grants/{grantId}/revoke");
        return ApiResponse.ok(grants.revoke(profileId, profileRev, grantId, body == null ? Map.of() : body));
    }
}
