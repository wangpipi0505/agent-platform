package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;

import java.util.List;
import java.util.regex.Pattern;

/** Portal skill reference reads and the same-code hop to the application registry. */
public final class SkillReferenceRoutes {
    public static final String KIND = "platform-skill-references";
    public static final String PORTAL = "/admin/skills/{code}/referenced-by";
    public static final String INTERNAL = "/internal/skills/{code}/references";
    public static final String ENTRY_ACTION = "proxy.skill.get.SkillController.references";
    public static final String READ_ACTION = "skill.references.read";
    private static final String CODE = "[A-Za-z][A-Za-z0-9_-]{0,63}";
    private static final Pattern ENTRY_PATH = Pattern.compile("/admin/skills/(" + CODE + ")/referenced-by");
    private static final Pattern READ_PATH = Pattern.compile("/internal/skills/(" + CODE + ")/references");

    private SkillReferenceRoutes() {}

    public static String skillCode(String receiver, String method, String path) {
        if (!"GET".equals(method)) return null;
        var pattern = switch (receiver) {
            case "skill" -> ENTRY_PATH;
            case "app" -> READ_PATH;
            default -> null;
        };
        if (pattern == null) return null;
        var match = pattern.matcher(path);
        return match.matches() ? match.group(1) : null;
    }

    public static ResourceBinding resource(SubjectKey subject, String code) {
        if (code == null || !code.matches(CODE)) throw AuthorityProtocol.denied();
        return new ResourceBinding(KIND, code, Digest.sha256(Json.canonical(
                List.of(KIND, subject.tenantId(), subject.principalId(), code))));
    }

    public static boolean downstream(String parentAction, String caller, ServiceCall child) {
        return ENTRY_ACTION.equals(parentAction) && "skill".equals(caller)
                && "app".equals(child.target()) && READ_ACTION.equals(child.action());
    }
}

