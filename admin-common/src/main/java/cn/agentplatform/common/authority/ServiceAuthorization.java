package cn.agentplatform.common.authority;

import cn.agentplatform.common.*;
import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.*;
import org.springframework.web.servlet.*;

/**
 * Runs after MVC has selected the real method/template, before controller argument resolution.
 * This is a capability gate; controllers must resolve domain metadata and requireResource before
 * touching protected payload. No header or body can assert caller, origin, action or resource access.
 */
public final class ServiceAuthorization implements AsyncHandlerInterceptor {
    private static final String FRAME=ServiceAuthorization.class.getName()+".frame";
    private static final String WORKLOAD=ServiceAuthorization.class.getName()+".workload";
    private final String serviceId;
    private final ServiceRoutePolicy routes;
    private final CurrentAuthorityClient authority;
    private final java.lang.reflect.Method healthHandler;
    private final java.lang.reflect.Method policyHandler;
    private final PolicyRequestVerifier policyVerifier;
    private final PlatformAccessClient buildAccess;

    public ServiceAuthorization(String serviceId,ServiceRoutePolicy routes,CurrentAuthorityClient authority){this(serviceId,routes,authority,null);}
    public ServiceAuthorization(String serviceId,ServiceRoutePolicy routes,CurrentAuthorityClient authority,java.lang.reflect.Method healthHandler) {
        this(serviceId,routes,authority,healthHandler,null,null);
    }
    public ServiceAuthorization(String serviceId,ServiceRoutePolicy routes,CurrentAuthorityClient authority,
            java.lang.reflect.Method healthHandler,java.lang.reflect.Method policyHandler,PolicyRequestVerifier policyVerifier) {
        this(serviceId, routes, authority, healthHandler, policyHandler, policyVerifier, null);
    }
    private ServiceAuthorization(String serviceId, ServiceRoutePolicy routes, CurrentAuthorityClient authority,
            java.lang.reflect.Method healthHandler, java.lang.reflect.Method policyHandler,
            PolicyRequestVerifier policyVerifier, PlatformAccessClient buildAccess) {
        if((policyHandler==null)!=(policyVerifier==null))throw new IllegalArgumentException("POLICY_HANDLER_VERIFIER_REQUIRED");
        this.policyHandler=policyHandler;this.policyVerifier=policyVerifier;
        if(!AuthorityProperties.SERVICES.contains(serviceId))throw new IllegalArgumentException("SERVICE_ID_INVALID");
        this.serviceId=serviceId;this.routes=Objects.requireNonNull(routes);this.authority=Objects.requireNonNull(authority);this.healthHandler=healthHandler;
        this.buildAccess = buildAccess;
    }
    public static ServiceAuthorization forBuildService(String serviceId, ServiceRoutePolicy routes, CurrentAuthorityClient authority,
            PlatformAccessClient buildAccess) {
        return new ServiceAuthorization(serviceId, routes, authority, null, null, null,
                Objects.requireNonNull(buildAccess));
    }
    /** Register this result as a bean. AbstractHandlerMapping discovers it across MVC and
     * additional RequestMappingInfo mappings, unlike MVC-local addInterceptors registration. */
    public org.springframework.web.servlet.handler.MappedInterceptor mappedInterceptor(){
        return new org.springframework.web.servlet.handler.MappedInterceptor(null,this);
    }
    boolean guards(String localService){return serviceId.equals(localService);}

    /** Select the service-ticket decoder for gateway-owned delegates before MVC resolves the action. */
    public boolean delegatedPortalRequest(HttpServletRequest request) {
        String method = request.getMethod();
        String path = request.getRequestURI();
        var consoleRead = ConsoleReadRoutes.match(method, path);
        if (consoleRead != null && serviceId.equals(consoleRead.target())) return true;
        if (PlanImportBinding.appCode(serviceId, method, path) != null) return true;
        return switch (serviceId) {
            case "app" -> PlatformBuildRoutes.serves(serviceId, method, path) || IntegrationRuntimeRoutes.metadata(method, path);
            case "engine" -> PortalRuntimeRoutes.publishedRunApp(method, path) != null
                    || DraftDebugBinding.starts(method, path)
                    || DraftDebugRunBinding.match(method, path) != null
                    || PortalTaskRoutes.match(method, path) != null
                    || PortalRuntimeRoutes.matches(method, path) || IntegrationRuntimeRoutes.taskRead(method, path)
                    || IntegrationRuntimeRoutes.taskCancel(method, path) || IntegrationRuntimeRoutes.resultFileRead(method, path);
            case "model", "skill" -> PlatformBuildRoutes.serves(serviceId, method, path);
            case "monitor" -> EvaluationCandidateBinding.portalTemplate(method, path) != null
                    || PlatformBuildRoutes.serves(serviceId, method, path);
            default -> false;
        };
    }
    @Override public boolean preHandle(HttpServletRequest request,HttpServletResponse response,Object handler) {
        // Nested servlet forwards/includes must not overwrite the outer dispatch's close handle.
        // Async redispatch is separate: afterConcurrentHandlingStarted already retired its frame.
        if(request.getAttribute(FRAME)!=null||request.getAttribute(WORKLOAD)!=null)throw AuthorityProtocol.denied();
        if(healthRequest(request)&&handler instanceof org.springframework.web.method.HandlerMethod method
                &&healthHandler.equals(method.getMethod())
                &&"/actuator/health".equals(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)))return true;
        if(policyHandler!=null&&handler instanceof org.springframework.web.method.HandlerMethod method
                &&policyHandler.equals(method.getMethod())&&PolicyRequestVerifier.PATH.equals(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))){
            Object proof=request.getAttribute(PolicyRequestVerifier.ATTRIBUTE);
            if(!(proof instanceof PolicyRequestVerifier.Proof verified))throw AuthorityProtocol.denied();
            policyVerifier.require(request,verified);return true;
        }
        var jwt=jwt();
        var call=new ServiceCall(serviceId,jwt.getClaimAsString("action"),
                AuthorityProtocol.resource(Json.tree(jwt.getClaims().get("resource"))));
        if("workload".equals(jwt.getClaimAsString("authority_mode")))
            request.setAttribute(WORKLOAD, requireWorkload(call));
        else {
            var current=requireRetained(call);
            // Retain the received, verified ticket only inside a request frame. Refresh always
            // reuses this exact call and route; it cannot acquire a new grant or wider operation.
            var frame=AuthorityContext.bindRetained(current,()->requireRetained(call),buildActor(request,current.current()));
            request.setAttribute(FRAME,frame);
        }
        return true;
    }

    private Actor buildActor(HttpServletRequest request, VerifiedAuthority current) {
        if (ConsoleReadRoutes.KIND.equals(current.call().resource().kind())) {
            // These exact GET handlers still use their legacy admin reader checks.
            // The verified gateway authorizes the read; the role is scoped to this MVC dispatch.
            var actor = current.actor();
            return new Actor(actor.tenantId(), actor.principalId(), Set.of("ADMIN"), actor.attributes());
        }
        if (!requiresBuildLookup(request)) return null;
        if (buildAccess == null) throw AuthorityProtocol.denied();
        var actor = current.actor();
        var subject = new SubjectKey(actor.tenantId(), actor.principalId());
        var lookup = PlatformBuildRoutes.sessionCall(routes, serviceId, subject);
        var ticket = authority.forward(current, lookup);
        var template = PlatformBuildRoutes.template(request.getMethod(), request.getRequestURI());
        String capability = PlatformBuildRoutes.requiredCapability(request.getMethod(), template);
        if ("monitor".equals(serviceId)) {
            buildAccess.require(ticket, subject, capability);
            return null;
        }
        var admin = buildAccess.isGlobalAdministrator(ticket, subject, capability);
        return new Actor(actor.tenantId(), actor.principalId(), Set.of(admin ? "ADMIN" : "EDITOR"), actor.attributes());
    }

    private boolean requiresBuildLookup(HttpServletRequest request) {
        return ("skill".equals(serviceId) || "monitor".equals(serviceId))
                && SkillReferenceRoutes.skillCode(serviceId, request.getMethod(), request.getRequestURI()) == null
                && PlatformBuildRoutes.serves(serviceId, request.getMethod(), request.getRequestURI());
    }
    /** Only opens the exact HTTP health candidate; preHandle still requires its registered method. */
    public boolean healthRequest(HttpServletRequest request){
        return healthHandler!=null&&"GET".equals(request.getMethod())&&"/actuator/health".equals(request.getServletPath());
    }
    public VerifiedAuthority require(ServiceCall call) {
        return requireRetained(call).current();
    }
    private HttpCurrentAuthorityClient.RetainedAuthorization requireRetained(ServiceCall call) {
        var jwt=jwt();var route=route(jwt,call,"delegated");
        HttpCurrentAuthorityClient.RetainedAuthorization retained;
        try {retained=authority.authorizeRetained(jwt.getTokenValue(),call);}
        catch(org.springframework.security.oauth2.jwt.JwtException expiredOrRetired){throw AuthorityProtocol.denied();}
        var result=retained.current();
        AuthorityProtocol.same(jwt.getClaimAsString("caller"),result.caller());
        AuthorityProtocol.same(jwt.getClaimAsString("tenant_id"),result.actor().tenantId());
        AuthorityProtocol.same(jwt.getSubject(),result.actor().principalId());
        AuthorityProtocol.same(call,result.call());
        // Origin survives a DELEGATED resume. Checking only sourceKind would launder integration
        // grants into admin aliases that deliberately share their action with the public v1 route.
        if ("INTEGRATION".equals(result.operation().originKind()) && !route.integrationAllowed()) {
            var op = Json.tree(jwt.getClaims().get("operation"));
            if (!op.path(IntegrationTaskRoutes.TASK_MARKER).asBoolean(false)
                    || !IntegrationTaskRoutes.downstream(result.caller(), call)) throw AuthorityProtocol.denied();
        }
        return retained;
    }
    public WorkloadAuthority requireWorkload(ServiceCall call) {
        var jwt=jwt();route(jwt,call,"workload");
        WorkloadAuthority result;
        try {result=authority.authorizeWorkload(jwt.getTokenValue(),call);}
        catch(org.springframework.security.oauth2.jwt.JwtException expiredOrRetired){throw AuthorityProtocol.denied();}
        AuthorityProtocol.same(jwt.getClaimAsString("caller"),result.caller());AuthorityProtocol.same(call,result.call());
        return result;
    }
    public static void requireWorkloadRequest(HttpServletRequest request, String caller, ServiceCall call) {
        if (!(request.getAttribute(WORKLOAD) instanceof WorkloadAuthority verified)) throw AuthorityProtocol.denied();
        AuthorityProtocol.same(caller, verified.caller());
        AuthorityProtocol.same(call, verified.call());
    }
    public VerifiedAuthority requireResource(ResourceBinding resource) {
        return AuthorityContext.requireFor(AuthorityContext.current().actor(),resource);
    }
    private ServiceRoutePolicy.Route route(Jwt jwt,ServiceCall call,String mode) {
        var operation=Json.tree(jwt.getClaims().get("operation"));
        MetadataSelectors.requirePurpose(call,jwt.getClaimAsString("caller"),mode,
            operation.path("source_kind").asText(),operation.path("origin_kind").asText());
        RunObservationSelectors.requirePurpose(call,jwt.getClaimAsString("caller"),mode,
            operation.path("source_kind").asText(),operation.path("origin_kind").asText());
        AuthorityProtocol.same("service",jwt.getClaimAsString("token_use"));
        AuthorityProtocol.same(mode,jwt.getClaimAsString("authority_mode"));
        AuthorityProtocol.same(serviceId,jwt.getClaimAsString("target"));
        AuthorityProtocol.same(serviceId,call.target());AuthorityProtocol.same(jwt.getClaimAsString("action"),call.action());
        AuthorityProtocol.same(AuthorityProtocol.resource(Json.tree(jwt.getClaims().get("resource"))),call.resource());
        var attributes=RequestContextHolder.getRequestAttributes();
        if(!(attributes instanceof ServletRequestAttributes servlet))throw AuthorityProtocol.denied();
        var request=servlet.getRequest();
        Object template=request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        var debugControl = DraftDebugRunBinding.match(request.getMethod(), request.getRequestURI());
        if ("engine".equals(serviceId) && (debugControl != null || DraftDebugRunBinding.KIND.equals(call.resource().kind()))) {
            if (debugControl == null || request.getQueryString() != null) throw AuthorityProtocol.denied();
            AuthorityProtocol.same(debugControl.template(), template);
            AuthorityProtocol.same(debugControl.call(), call);
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("source_kind").asText());
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
        }
        if ("app".equals(serviceId) && DraftDebugRunBinding.ACCESS.equals(template)) {
            AuthorityProtocol.same(DraftDebugRunBinding.ACCESS, request.getRequestURI());
            AuthorityProtocol.same("POST", request.getMethod());
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("engine", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same(DraftDebugRunBinding.ACCESS_ACTION, call.action());
            AuthorityProtocol.same(DraftDebugRunBinding.of(call.resource().id()), call.resource());
            AuthorityProtocol.same("PORTAL", operation.path("source_kind").asText());
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            if (request.getQueryString() != null) throw AuthorityProtocol.denied();
        }
        String skillReferenceCode = SkillReferenceRoutes.skillCode(serviceId, request.getMethod(), request.getRequestURI());
        if (skillReferenceCode != null || SkillReferenceRoutes.KIND.equals(call.resource().kind())) {
            boolean read = "app".equals(serviceId);
            if (skillReferenceCode == null || request.getQueryString() != null) throw AuthorityProtocol.denied();
            AuthorityProtocol.same(read ? SkillReferenceRoutes.INTERNAL : SkillReferenceRoutes.PORTAL, template);
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same(read ? "skill" : "gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            AuthorityProtocol.same("PORTAL", operation.path("source_kind").asText());
            AuthorityProtocol.same(read ? SkillReferenceRoutes.READ_ACTION : SkillReferenceRoutes.ENTRY_ACTION, call.action());
            var subject = new SubjectKey(jwt.getClaimAsString("tenant_id"), jwt.getSubject());
            AuthorityProtocol.same(SkillReferenceRoutes.resource(subject, skillReferenceCode), call.resource());
        }
        if ("app".equals(serviceId) && (DraftDebugBinding.ACCESS.equals(template) || DraftDebugBinding.READ.equals(template))) {
            boolean read = DraftDebugBinding.READ.equals(template);
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same(read ? "engine" : "gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("source_kind").asText());
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            AuthorityProtocol.same(DraftDebugBinding.KIND, call.resource().kind());
            AuthorityProtocol.same(read ? DraftDebugBinding.READ_ACTION : DraftDebugBinding.ACCESS_ACTION, call.action());
            if (read) {
                String code = DraftDebugBinding.readApp(request.getMethod(), request.getRequestURI());
                if (code == null) throw AuthorityProtocol.denied();
                AuthorityProtocol.same(DraftDebugBinding.readSelectors(code, request.getQueryString()).resource(), call.resource());
            } else {
                AuthorityProtocol.same("POST", request.getMethod());
                AuthorityProtocol.same(DraftDebugBinding.ACCESS, request.getRequestURI());
                if (request.getQueryString() != null) throw AuthorityProtocol.denied();
            }
        }
        String planImportApp = PlanImportBinding.appCode(serviceId, request.getMethod(), request.getRequestURI());
        if (planImportApp != null || "app-flow-draft".equals(call.resource().kind())) {
            if (planImportApp == null || request.getQueryString() != null) throw AuthorityProtocol.denied();
            boolean receiver = "app".equals(serviceId);
            AuthorityProtocol.same(receiver ? PlanImportBinding.INTERNAL_TEMPLATE : PlanImportBinding.TEMPLATE, template);
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same(receiver ? "engine" : "gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            AuthorityProtocol.same("PORTAL", operation.path("source_kind").asText());
            AuthorityProtocol.same(receiver ? PlanImportBinding.WRITE : PlanImportBinding.ENTER, call.action());
            AuthorityProtocol.same(PlanImportBinding.draft(planImportApp), call.resource());
        }
        if ("app".equals(serviceId) && IntegrationRuntimeRoutes.metadata(request.getMethod(), request.getRequestURI())) {
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("INTEGRATION", operation.path("origin_kind").asText());
            AuthorityProtocol.same(IntegrationRuntimeRoutes.call(routes, request.getMethod(), request.getRequestURI()), call);
        }
        String publishedApp = PortalRuntimeRoutes.publishedRunApp(request.getMethod(), request.getRequestURI());
        if ("engine".equals(serviceId) && publishedApp != null) {
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("source_kind").textValue());
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").textValue());
            AuthorityProtocol.same("proxy.engine.post.RunController.run", call.action());
            if (!IntegrationTaskRoutes.versionRoot(call.resource())
                    || !call.resource().id().startsWith(publishedApp + "@")) throw AuthorityProtocol.denied();
        }
        boolean integration = "INTEGRATION".equals(operation.path("origin_kind").textValue());
        String integrationApp = IntegrationTaskRoutes.application(request.getMethod(), request.getRequestURI());
        if (IntegrationRuntimeRoutes.isScopedRuntimeSelector(call.resource())
                || ("engine".equals(serviceId) && integration
                        && integrationApp == null
                        && IntegrationRuntimeRoutes.supported(request.getMethod(), request.getRequestURI()))) {
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("INTEGRATION", operation.path("origin_kind").textValue());
            var identity = IntegrationSource.decisionIdentity(operation.get("integration_credential"), Json.tree(jwt.getClaims()));
            var expected = IntegrationRuntimeRoutes.taskCall(routes, request.getMethod(), request.getRequestURI(),
                    identity.path("app_code").textValue());
            AuthorityProtocol.same(expected, call);
            IntegrationRuntimeRoutes.requireTaskQuery(request.getRequestURI(), request.getQueryString());
        }
        if ("engine".equals(serviceId) && integration && integrationApp != null) {
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same(true, operation.path(IntegrationTaskRoutes.TASK_MARKER).asBoolean(false));
            var identity = IntegrationSource.decisionIdentity(operation.get("integration_credential"), Json.tree(jwt.getClaims()));
            AuthorityProtocol.same(integrationApp, identity.path("app_code").textValue());
            AuthorityProtocol.same(IntegrationTaskRoutes.startCall(integrationApp, call.resource()), call);
            IntegrationRuntimeRoutes.requireTaskQuery(request.getRequestURI(), request.getQueryString());
        }
        if ("engine".equals(serviceId) && !integration && PortalTaskRoutes.ownsTemplate(request.getMethod(), template)) {
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("source_kind").asText());
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            var matched = PortalTaskRoutes.match(request.getMethod(), request.getRequestURI());
            if (matched == null) throw AuthorityProtocol.denied();
            AuthorityProtocol.same(matched.call(routes), call);
        }
        if (PortalTaskRoutes.ACCESS_PATH.equals(template)) {
            AuthorityProtocol.same("engine", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            PortalTaskRoutes.permission(call.resource());
        }
        if (PortalRuntimeRoutes.ACCESS_PATH.equals(template)) {
            AuthorityProtocol.same("engine", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").textValue());
            AuthorityProtocol.same(PortalRuntimeRoutes.accessCall(call.resource()), call);
        }
        var consoleRead = ConsoleReadRoutes.match(request.getMethod(), request.getRequestURI());
        boolean consoleTarget = consoleRead != null && serviceId.equals(consoleRead.target());
        boolean consoleUpstream = ConsoleReadRoutes.upstreamTemplate(serviceId, request.getMethod(), Objects.toString(template, ""))
                && ConsoleReadRoutes.KIND.equals(call.resource().kind());
        if (consoleUpstream) {
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("monitor", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            var subject = new SubjectKey(jwt.getClaimAsString("tenant_id"), jwt.getSubject());
            ConsoleReadRoutes.requireUpstreamResource(subject, call.resource(), serviceId, request.getMethod(), Objects.toString(template, ""));
        } else if (consoleTarget || ConsoleReadRoutes.KIND.equals(call.resource().kind())) {
            AuthorityProtocol.same(true, consoleTarget);
            AuthorityProtocol.same(template, consoleRead.template());
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            var subject = new SubjectKey(jwt.getClaimAsString("tenant_id"), jwt.getSubject());
            AuthorityProtocol.same(ConsoleReadRoutes.call(routes, subject, consoleRead, request), call);
        }
        boolean consoleAccess = "app".equals(serviceId) && ConsoleReadRoutes.ACCESS.equals(template);
        if (consoleAccess || "platform-console-access".equals(call.resource().kind())) {
            AuthorityProtocol.same(true, consoleAccess);
            AuthorityProtocol.same("POST", request.getMethod());
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            AuthorityProtocol.same("platform-console-access", call.resource().kind());
        }
        boolean buildWrite = "app".equals(serviceId) && PlatformBuildRoutes.BUILD_WRITE.equals(template);
        if (buildWrite || "platform-build-write".equals(call.resource().kind())) {
            AuthorityProtocol.same(true, buildWrite);
            AuthorityProtocol.same("POST", request.getMethod());
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            AuthorityProtocol.same("platform-build-write", call.resource().kind());
        }
        boolean runAudit = "engine".equals(serviceId) && PlatformBuildRoutes.RUN_AUDIT.equals(template);
        if ("platform-build".equals(call.resource().kind()) || requiresBuildLookup(request)
                || PlatformBuildRoutes.SESSION.equals(template) || runAudit) {
            AuthorityProtocol.same("delegated", mode);
            AuthorityProtocol.same("PORTAL", operation.path("origin_kind").asText());
            var subject = new SubjectKey(jwt.getClaimAsString("tenant_id"), jwt.getSubject());
            if (runAudit) {
                AuthorityProtocol.same("monitor", jwt.getClaimAsString("caller"));
                AuthorityProtocol.same(PlatformBuildRoutes.RUN_AUDIT, request.getRequestURI());
                AuthorityProtocol.same(PlatformBuildRoutes.runAudit(routes, subject), call);
            } else if (PlatformBuildRoutes.SESSION.equals(template)) {
                AuthorityProtocol.same(PlatformBuildRoutes.SESSION, request.getRequestURI());
                AuthorityProtocol.same(PlatformBuildRoutes.sessionCall(routes, jwt.getClaimAsString("caller"), subject), call);
            } else if (PlatformBuildRoutes.isMcpProfileResolve(call, subject)) {
                AuthorityProtocol.same("skill", jwt.getClaimAsString("caller"));
                AuthorityProtocol.same("GET", request.getMethod());
                AuthorityProtocol.same(PlatformBuildRoutes.MCP_PROFILE_RESOLVE_PATH, template);
                if (request.getQueryString() != null) throw AuthorityProtocol.denied();
            } else {
                var buildTemplate = PlatformBuildRoutes.template(request.getMethod(), request.getRequestURI());
                AuthorityProtocol.same(template, buildTemplate);
                AuthorityProtocol.same("gateway", jwt.getClaimAsString("caller"));
                AuthorityProtocol.same(PlatformBuildRoutes.call(routes, request.getMethod(), buildTemplate, subject), call);
            }
        }
        if ("engine".equals(serviceId) && "gateway".equals(jwt.getClaimAsString("caller"))
                && "PORTAL".equals(operation.path("origin_kind").asText())
                && PortalRuntimeRoutes.ownsTemplate(template)) {
            var expected = PortalRuntimeRoutes.call(routes, request.getMethod(), request.getRequestURI(),
                    request.getParameterValues("appCode"));
            if (!PortalRuntimeRoutes.isPinnedTaskCall(call, expected.resource().id()))
                AuthorityProtocol.same(expected, call);
            else AuthorityProtocol.same(expected.action(), call.action());
        }
        return routes.routes().stream().filter(row->mode.equals(row.mode())
            &&Objects.equals(jwt.getClaimAsString("caller"),row.caller())&&serviceId.equals(row.target())
            &&request.getMethod().equals(row.method())&&Objects.equals(template,row.template())
            &&call.action().equals(row.action())).findFirst().orElseThrow(AuthorityProtocol::denied);
    }
    private static Jwt jwt() {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(auth==null||!auth.isAuthenticated()||!(auth.getPrincipal() instanceof Jwt jwt))throw AuthorityProtocol.denied();
        return jwt;
    }
    @Override public void afterCompletion(HttpServletRequest request,HttpServletResponse response,Object handler,Exception error){clear(request);}
    @Override public void afterConcurrentHandlingStarted(HttpServletRequest request,HttpServletResponse response,Object handler){clear(request);}
    private static void clear(HttpServletRequest request){
        if(request.getAttribute(FRAME) instanceof AuthorityContext frame){request.removeAttribute(FRAME);frame.close();}
        request.removeAttribute(WORKLOAD);
    }
}
