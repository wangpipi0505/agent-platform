package cn.agentplatform.common.authority;

import java.util.Set;

/** EX-10 authority edge for comparing a declaration with one exact registered skill contract. */
public final class CapabilityPackageBindingCalls {
    public static final String SKILL_TEMPLATE = "/internal/capability-package-skills/{code}/versions/{version}";
    public static final String SKILL_ACTION = "skill.capability-package.metadata.read";
    private static final Set<String> PARENT_ACTIONS = Set.of(
            "proxy.app.post.CapabilityPackageBindingController.resolve",
            "proxy.app.post.CapabilityPackageApplicationsController.create");

    private CapabilityPackageBindingCalls() {}

    public static boolean acceptsParent(String caller, String target, String action, ResourceBinding resource, String origin) {
        return "gateway".equals(caller) && "app".equals(target) && PARENT_ACTIONS.contains(action)
                && resource != null && "platform-build".equals(resource.kind()) && "PORTAL".equals(origin);
    }

    public static boolean exactPath(String path) {
        return path.matches("/internal/capability-package-skills/[A-Za-z][A-Za-z0-9_-]{0,63}/versions/[1-9][0-9]{0,9}");
    }
}
