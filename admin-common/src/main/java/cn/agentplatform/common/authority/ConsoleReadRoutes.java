package cn.agentplatform.common.authority;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import jakarta.servlet.http.HttpServletRequest;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Read-only portal entry points whose grant is selected by page, tenant and, where supported, application. */
public final class ConsoleReadRoutes {
    public static final String ACCESS = "/internal/platform-authorization/console-read";
    public static final String KIND = "platform-console-read";
    public static final String FLOW_MODELS = "/admin/apps/{code}/flow-models";
    private static final String CODE = "[A-Za-z][A-Za-z0-9_-]{0,63}";
    private static final String ID = "[A-Za-z0-9][A-Za-z0-9_-]{0,127}";
    private static final String EXPERIENCES = "/admin/apps/{code}/experiences";
    private static final String NUMBER = "[1-9][0-9]{0,18}";
    private static final String RUNTIME = "runtime.operate";
    private static final String INTEGRATION = "integration.manage";
    private static final String PLATFORM = "platform.admin";

    public record Route(String target, String template, Pattern path, String capability,
                        List<String> pages, boolean applicationScoped) {}

    private static final List<Route> ROUTES = List.of(
            tenant("monitor", "/admin/operations/overview", RUNTIME, "/operations"),
            tenant("monitor", "/admin/operations/alerts", RUNTIME, "/operations"),
            tenant("skill", "/admin/services", RUNTIME, "/services"),
            match("skill", "/admin/services/{}", "/admin/services/" + CODE, RUNTIME, false, "/services"),
            tenant("monitor", "/admin/statistics", PLATFORM, "/statistics"),
            tenant("monitor", "/admin/statistics/snapshots", PLATFORM, "/statistics"),
            match("monitor", "/admin/statistics/snapshots/{id}", "/admin/statistics/snapshots/" + ID,
                    PLATFORM, false, "/statistics"),
            tenant("app", "/admin/system/status", PLATFORM, "/system"),
            tenant("model", "/admin/model-health", PLATFORM, "/system"),
            tenant("model", "/admin/model-providers/fixture", PLATFORM, "/system"),
            tenant("skill", "/admin/skills/fixture", PLATFORM, "/system"),
            match("model", "/admin/model-health/{}", "/admin/model-health/" + NUMBER, PLATFORM, false, "/system"),
            tenant("app", "/admin/capability-packages", PLATFORM, "/capability-packages"),
            match("app", "/admin/capability-packages/{}", "/admin/capability-packages/" + NUMBER, PLATFORM, false,
                    "/capability-packages"),
            tenant("app", "/admin/onboarding-templates", PLATFORM, "/onboarding/templates"),
            tenant("app", "/admin/onboarding-sessions", PLATFORM, "/onboarding/templates"),
            tenant("app", "/admin/onboarding-sessions/templates", PLATFORM, "/onboarding/templates"),
            match("app", "/admin/onboarding-templates/{code}", "/admin/onboarding-templates/" + CODE,
                    PLATFORM, false, "/onboarding/templates"),
            match("app", "/admin/onboarding-sessions/{sessionId}", "/admin/onboarding-sessions/os_[0-9a-f]{32}",
                    PLATFORM, false, "/onboarding/templates"),
            tenant("app", "/admin/connection-profiles", INTEGRATION, "/integration/console"),
            tenant("app", "/admin/integration-profiles", INTEGRATION, "/integration/console"),
            match("app", "/admin/integration-profiles/{profileId}", "/admin/integration-profiles/" + CODE,
                    INTEGRATION, false, "/integration/console"),
            tenant("app", "/admin/environment-bindings", INTEGRATION, "/integration/console"),
            match("app", EXPERIENCES, "/admin/apps/" + CODE + "/experiences", INTEGRATION, true,
                    "/integration/console"),
            match("app", "/admin/config-releases", "/admin/config-releases", INTEGRATION, true,
                    "/integration/console", "/approvals"),
            match("app", "/admin/config-releases/{releaseId}", "/admin/config-releases/" + ID, INTEGRATION, false,
                    "/integration/console", "/approvals"),
            match("skill", "/admin/plugins", "/admin/plugins", RUNTIME, true, "/assets/plugins", "/runs"),
            match("skill", "/admin/plugins/{versionId}/grants", "/admin/plugins/" + NUMBER + "/grants",
                    RUNTIME, true, "/assets/plugins", "/runs"),
            match("skill", "/admin/mcp-connections/{id}", "/admin/mcp-connections/" + CODE,
                    RUNTIME, true, "/assets/mcp", "/runs"),
            match("skill", "/admin/mcp-connections/{id}/tools", "/admin/mcp-connections/" + CODE + "/tools",
                    RUNTIME, true, "/assets/mcp", "/runs"),
            match("model", FLOW_MODELS, "/admin/apps/" + CODE + "/flow-models", "agent.build", true),
            match("engine", "/admin/runs/page", "/admin/runs/page", RUNTIME, true, "/runs"),
            match("engine", "/admin/console/tasks/{id}", "/admin/console/tasks/task-[a-f0-9]{20}", RUNTIME, true,
                    "/tasks"),
            match("engine", "/admin/console/runs/{id}", "/admin/console/runs/r_[0-9a-f]{32}", RUNTIME, true,
                    "/runs/:runId"),
            match("engine", "/admin/console/sessions/{id}", "/admin/console/sessions/s_[0-9a-f]{32}", RUNTIME, true,
                    "/sessions/:sessionId"));

    private ConsoleReadRoutes() {}

    private static Route tenant(String target, String path, String capability, String page) {
        return match(target, path, Pattern.quote(path), capability, false, page);
    }

    private static Route match(String target, String template, String regex, String capability,
                               boolean applicationScoped, String... pages) {
        return new Route(target, template, Pattern.compile(regex), capability, List.of(pages), applicationScoped);
    }

    public static Route match(String method, String path) {
        if (!"GET".equals(method)) return null;
        return ROUTES.stream().filter(route -> route.path().matcher(path).matches()).findFirst().orElse(null);
    }

    public static Route requireTemplate(String template) {
        return ROUTES.stream().filter(route -> route.template().equals(template)).findFirst()
                .orElseThrow(AuthorityProtocol::denied);
    }

    public static boolean workspaceAssetRead(Route route) {
        return "skill".equals(route.target()) && route.applicationScoped();
    }

    public static String application(Route route, HttpServletRequest request) {
        var values = request.getParameterValues("appCode");
        if (FLOW_MODELS.equals(route.template())) {
            if (request.getQueryString() != null) throw AuthorityProtocol.denied();
            return request.getRequestURI().split("/", 5)[3];
        }
        if (EXPERIENCES.equals(route.template())) {
            String app = request.getRequestURI().split("/", 5)[3];
            if (values != null && (values.length != 1 || !app.equals(values[0]))) throw AuthorityProtocol.denied();
            return app;
        }
        if (!route.applicationScoped() || values == null) return null;
        if (values.length != 1 || !values[0].matches(CODE)) throw AuthorityProtocol.denied();
        return values[0];
    }

    public static ResourceBinding accessResource(SubjectKey subject, Route route, String appCode) {
        if (appCode != null && (!route.applicationScoped() || !appCode.matches(CODE))) throw AuthorityProtocol.denied();
        return resource(subject, "platform-console-access",
                List.of(route.template(), Objects.toString(appCode, "")));
    }

    public static ServiceCall accessCall(ServiceRoutePolicy routes, SubjectKey subject, Route route, String appCode) {
        var operation = routes.require("gateway", "app", "POST", ACCESS);
        return new ServiceCall(operation.target(), operation.action(), accessResource(subject, route, appCode));
    }

    public static ServiceCall call(ServiceRoutePolicy routes, SubjectKey subject, Route route, HttpServletRequest request) {
        var operation = routes.require("gateway", route.target(), "GET", route.template());
        String query = Objects.toString(request.getQueryString(), "");
        if (query.length() > 4096) throw AuthorityProtocol.denied();
        if ("/admin/model-health".equals(route.template()) && !query.isEmpty()) throw AuthorityProtocol.denied();
        var resource = resource(subject, KIND, sourceIdentity(subject, route.template()),
                List.of(route.template(), request.getRequestURI(), query, Objects.toString(application(route, request), "")));
        return new ServiceCall(operation.target(), operation.action(), resource);
    }

    private static ResourceBinding resource(SubjectKey subject, String kind, List<String> selectors) {
        return resource(subject, kind, PlatformBuildRoutes.resource(subject).id(), selectors);
    }

    private static ResourceBinding resource(SubjectKey subject, String kind, String identity, List<String> selectors) {
        return new ResourceBinding(kind, identity, Digest.sha256(Json.canonical(
                List.of(kind, identity, subject.tenantId(), subject.principalId(), selectors))));
    }

    private static String sourceIdentity(SubjectKey subject, String template) {
        return Digest.sha256(Json.canonical(List.of(subject.tenantId(), subject.principalId(), template)));
    }

    static boolean upstreamTemplate(String target, String method, String template) {
        return upstreamOrigin(target, method, template) != null;
    }

    private static String upstreamOrigin(String target, String method, String template) {
        if ("engine".equals(target) && "GET".equals(method)) {
            if ("/internal/operations/overview".equals(template)) return "/admin/operations/overview";
            if ("/internal/statistics".equals(template)) return "/admin/statistics";
        }
        if ("model".equals(target) && "POST".equals(method) && "/internal/statistics/query".equals(template))
            return "/admin/statistics";
        return null;
    }

    public static ServiceCall upstreamCall(ServiceRoutePolicy routes, VerifiedAuthority current, String target,
                                           String method, String template) {
        var subject = new SubjectKey(current.actor().tenantId(), current.actor().principalId());
        AuthorityProtocol.same("gateway", current.caller());
        requireUpstreamResource(subject, current.call().resource(), target, method, template);
        var route = routes.require("monitor", target, method, template);
        return new ServiceCall(target, route.action(), current.call().resource());
    }

    static void requireUpstreamResource(SubjectKey subject, ResourceBinding resource, String target, String method,
                                        String template) {
        String origin = upstreamOrigin(target, method, template);
        if (origin == null) throw AuthorityProtocol.denied();
        AuthorityProtocol.same(KIND, resource.kind());
        AuthorityProtocol.same(sourceIdentity(subject, origin), resource.id());
    }
}
