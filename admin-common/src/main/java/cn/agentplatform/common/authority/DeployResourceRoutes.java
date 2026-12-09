package cn.agentplatform.common.authority;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;

import java.util.Set;
import java.util.regex.Pattern;

/** Read-only deployment checks retain the original portal or integration application binding. */
public final class DeployResourceRoutes {
    public static final String SNAPSHOT = "app.deploy-resource-snapshot.read";
    public static final String SKILL = "skill.deploy-resources.check";
    public static final String MODEL = "model.deploy-resources.check";
    public static final String DIAGNOSTIC = "proxy.engine.get.ResourceManifestController.manifest";
    private static final Pattern ENVIRONMENT = Pattern.compile("[a-z][a-z0-9-]{0,31}");

    private DeployResourceRoutes() {}

    public static boolean diagnostic(ResourceBinding root, String code) {
        return PortalRuntimeRoutes.resourceManifestResource(code).equals(root);
    }

    public static boolean applicationVersion(ResourceBinding root, String code, int version, String candidate) {
        return IntegrationTaskRoutes.versionRoot(root) && (code + "@" + version).equals(root.id())
                && root.versionDigest().equals(candidate);
    }

    public static VerifiedAuthority requireReceiver(String target, String action, String appCode) {
        var current = AuthorityContext.current();
        var root = current.call().resource();
        var operation = current.operation();
        MetadataSelectors.code(appCode);
        boolean version = IntegrationTaskRoutes.versionRoot(root) && root.id().startsWith(appCode + "@");
        boolean portal = operation != null && "PORTAL".equals(operation.originKind())
                && (version || diagnostic(root, appCode) || PortalRuntimeRoutes.appResource(appCode).equals(root)
                    || PortalRuntimeRoutes.sessionForApp(root, appCode));
        boolean integration = operation != null && "INTEGRATION".equals(operation.originKind()) && version;
        if (!"engine".equals(current.caller()) || !target.equals(current.call().target())
                || !action.equals(current.call().action()) || !(portal || integration)
                || !root.equals(operation.resource())) throw AuthorityProtocol.denied();
        return current;
    }

    public static void requireEnvironment(Actor actor, String environment) {
        if (environment == null || !ENVIRONMENT.matcher(environment).matches())
            throw new PlatformException(400, "INVALID_INPUT", "environment 格式不合法");
        Set<String> allowed = actor.attributes().getOrDefault("environment", Set.of());
        if (!allowed.isEmpty() && !allowed.contains(environment))
            throw new PlatformException(403, "CONFIG_ENVIRONMENT_DENIED", "环境不在已授权范围内");
    }
}
