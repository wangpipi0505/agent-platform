package cn.agentplatform.common;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** 应用准入、工具筛选、回放与执行共用角色语义。属性范围及空技能守卫仍由各入口独立检查。 */
public record RoleGuard(Set<String> roles, boolean any) {
    public RoleGuard {
        roles = Set.copyOf(roles);
    }

    public static RoleGuard parse(JsonNode guard) {
        String mode = guard.has("rolesMode") ? guard.path("rolesMode").textValue() : "all";
        if (!"any".equals(mode) && !"all".equals(mode))
            throw new IllegalArgumentException("守卫角色匹配方式只能为 all 或 any");
        var declared = guard.path("roles");
        if (!declared.isMissingNode() && !declared.isArray())
            throw new IllegalArgumentException("守卫角色必须为明确字符串数组");
        var roles = new HashSet<String>();
        for (var role : declared) {
            if (!role.isTextual() || role.textValue().isBlank())
                throw new IllegalArgumentException("守卫角色必须为明确字符串数组");
            roles.add(role.textValue());
        }
        return new RoleGuard(roles, "any".equals(mode));
    }

    public boolean matches(Actor actor) {
        return roles.isEmpty() || actor.roles().contains("ADMIN")
                || (any ? !Collections.disjoint(roles, actor.roles()) : actor.roles().containsAll(roles));
    }

    public void require(Actor actor) {
        if (!matches(actor))
            throw new PlatformException(403, "SYS-APP-4031", "当前账号没有此操作权限");
    }

    /** 发布检查比较声明，不用发布者的 ADMIN 权限代替应用声明。any 应用每个独立入口都要满足技能。 */
    public boolean covers(RoleGuard skill) {
        if (skill.roles.isEmpty()) return true;
        if (roles.isEmpty()) return false;
        if (!any) return skill.any ? !Collections.disjoint(roles, skill.roles) : roles.containsAll(skill.roles);
        if (skill.any) return skill.roles.containsAll(roles);
        return roles.size() == 1 && roles.equals(skill.roles);
    }
}
