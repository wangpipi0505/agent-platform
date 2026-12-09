package cn.agentplatform.common.authority;

import java.util.Set;
import java.util.regex.Pattern;

/** The integration AGENT admission and its fixed, same-version execution edges. */
public final class IntegrationTaskRoutes {
    public static final String CREATE = "proxy.engine.post.TaskController.create";
    public static final String METADATA = "app.integration.published.metadata.read";
    public static final String METADATA_PATH = "/internal/apps/{code}/integration-published-metadata";
    public static final String TASK_MARKER = "integration_task";
    public static final String FLOW_SKILL_EXECUTE = "skill.flow.execute";
    public static final String FLOW_SKILL_FACT = "skill.flow.fact.read";
    public static final String FLOW_SKILL_EXECUTE_PATH = "/internal/owned-flow/skills/{code}/calls/{callId}/execute";
    public static final String FLOW_SKILL_FACT_PATH = "/internal/owned-flow/skill-facts/{callId}";
    private static final Pattern SUBMIT = Pattern.compile("/v1/apps/([A-Za-z][A-Za-z0-9_-]{0,63})/tasks");
    private static final Pattern APP_VERSION = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}@[1-9][0-9]{0,9}");

    private IntegrationTaskRoutes() {}

    public static String application(String method, String path) {
        var match = SUBMIT.matcher(path);
        return "POST".equals(method) && match.matches() ? match.group(1) : null;
    }

    public static ServiceCall metadataCall(String app) {
        return new ServiceCall("app", METADATA, IntegrationRuntimeRoutes.application(app));
    }

    public static ServiceCall startCall(String app, ResourceBinding version) {
        var call = new ServiceCall("engine", CREATE, version);
        if (!starts(call, app)) throw AuthorityProtocol.denied();
        return call;
    }

    public static boolean starts(ServiceCall call, String app) {
        return "engine".equals(call.target()) && CREATE.equals(call.action())
                && versionRoot(call.resource()) && call.resource().id().startsWith(app + "@");
    }

    public static boolean submitRoles(Set<String> roles) {
        return roles.contains("AGENT_OPERATOR") || roles.contains("AGENT_ADMIN");
    }

    public static boolean versionRoot(ResourceBinding root) {
        return root != null && "app-version".equals(root.kind()) && APP_VERSION.matcher(root.id()).matches()
                && root.versionDigest().matches("[0-9a-f]{64}");
    }

    public static boolean downstream(String caller, ServiceCall call) {
        if (!versionRoot(call.resource())) return false;
        if ("engine".equals(caller))
            return ("app".equals(call.target()) && Set.of("app.published.read", DeployResourceRoutes.SNAPSHOT).contains(call.action()))
                    || ("model".equals(call.target()) && Set.of("model.chat-stream", DeployResourceRoutes.MODEL).contains(call.action()))
                    || ("skill".equals(call.target()) && Set.of(DeployResourceRoutes.SKILL, FLOW_SKILL_EXECUTE, FLOW_SKILL_FACT).contains(call.action()));
        if ("skill".equals(caller) && "engine".equals(call.target())) return flowSkillCallback(call.action());
        return "model".equals(caller) && "engine".equals(call.target()) && "material.scope.read".equals(call.action());
    }

    public static boolean flowSkillCallback(String action) {
        return Set.of("tool.authority.read", "tool.claim", "tool.submit", "tool.fact.record").contains(action);
    }

    public static boolean flowSkillHop(String parent, String next) {
        return switch (parent) {
            case FLOW_SKILL_EXECUTE -> flowSkillCallback(next);
            case FLOW_SKILL_FACT -> "tool.authority.read".equals(next);
            default -> false;
        };
    }

    public static void requireFlowSkill(VerifiedAuthority authority, String action) {
        if (!"INTEGRATION".equals(authority.operation().originKind())
                || !"DELEGATED".equals(authority.operation().sourceKind())
                || !"engine".equals(authority.caller()) || !"skill".equals(authority.call().target())
                || !action.equals(authority.call().action()) || !versionRoot(authority.call().resource())
                || !submitRoles(authority.actor().roles())) throw AuthorityProtocol.denied();
    }

    public static boolean modelExecution(VerifiedAuthority authority) {
        return "INTEGRATION".equals(authority.operation().originKind())
                && "DELEGATED".equals(authority.operation().sourceKind())
                && "model".equals(authority.call().target()) && downstream(authority.caller(), authority.call());
    }
}
