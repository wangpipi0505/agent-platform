package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.TraceContextFilter;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import cn.agentplatform.common.authority.DraftDebugBinding;
import cn.agentplatform.common.authority.PortalTaskRoutes;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.common.authority.SubjectKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

@Service
public class PlatformAccessService {
    private static final ServiceRoutePolicy PROFILE_WRITE_ROUTES = new ServiceRoutePolicy();
    private static final String ACTIVE_GRANTS = """
            from app.platform_user_role g
            left join app.role_capability c on c.role=g.platform_role and c.enabled
            left join app.capability_page p on p.capability=c.capability and p.enabled
              and p.page_roles @> ARRAY[g.platform_role::text]
            where g.tenant_id=? and g.subject=? and g.status='ACTIVE'
              and (g.expires_at is null or g.expires_at>statement_timestamp())
            """;

    public static final String VIEW = "agent.view";
    public static final String BUILD = "agent.build";
    public static final String PUBLISH = "agent.publish";
    public static final String GRANT = "auth.grant";

    private final JdbcTemplate db;
    @Value("${agent.security.mode:}")
    private String securityMode;

    public PlatformAccessService(JdbcTemplate db) {
        this.db = db;
    }

    public SessionAccess session(Actor identity) {
        var rows = access(identity);
        var roles = new TreeSet<String>();
        var globalRoles = new TreeSet<String>();
        var capabilities = new TreeSet<String>();
        var pages = new TreeSet<String>();
        for (var row : rows) {
            roles.add(row.role());
            if (row.applications().isEmpty()) globalRoles.add(row.role());
            if (row.capability() == null || (!row.capability().startsWith("agent.") && !row.applications().isEmpty()))
                continue;
            capabilities.add(row.capability());
            if (row.page() != null) pages.add(row.page());
        }
        return new SessionAccess(identity.tenantId(), identity.principalId(), roles, globalRoles, capabilities, pages, scope(rows, VIEW));
    }

    public ApplicationScope scope(Actor identity, String capability) {
        return scope(access(identity), capability);
    }

    public java.util.Map<String, ApplicationScope> runtime(Actor identity) {
        var byRole = new java.util.TreeMap<String, ApplicationScope>();
        var rows = access(identity);
        for (var role : rows.stream().map(AccessRow::role).distinct().toList()) {
            var permitted = scope(rows.stream().filter(row -> role.equals(row.role())).toList(), VIEW);
            if (permitted.all() || !permitted.codes().isEmpty()) byRole.put(role, permitted);
        }
        return java.util.Map.copyOf(byRole);
    }

    private static ApplicationScope scope(List<AccessRow> rows, String capability) {
        var apps = new TreeSet<String>();
        for (var row : rows) {
            if (!capability.equals(row.capability())) continue;
            if (row.applications().isEmpty()) return new ApplicationScope(true, Set.of());
            apps.addAll(row.applications());
        }
        return new ApplicationScope(false, apps);
    }

    public record OwnedTaskDecision(String appCode, String permission, boolean reasonRequired,
                                    boolean canConfirm, boolean canExecute) {}

    public OwnedTaskDecision requireOwnedTask(Actor identity, String permission, String appCode) {
        var rows = access(identity);
        boolean execute = scope(rows, PortalTaskRoutes.EXECUTE).allows(appCode);
        boolean operate = scope(rows, PortalTaskRoutes.OPERATE).allows(appCode);
        boolean reasonRequired = !execute && operate;
        boolean allowedAsOperator = PortalTaskRoutes.EXECUTE.equals(permission) && reasonRequired;
        boolean permitted = PortalTaskRoutes.CONTROL.equals(permission)
                || allowedAsOperator || scope(rows, permission).allows(appCode);
        if (!scope(rows, VIEW).allows(appCode) || !permitted)
            throw new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许此操作");
        return new OwnedTaskDecision(appCode, permission, reasonRequired,
                scope(rows, PortalTaskRoutes.CONFIRM).allows(appCode), execute || operate);
    }

    public void require(Actor identity, String capability, String appCode) {
        if (!scope(identity, capability).allows(appCode)) {
            throw new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许此操作");
        }
    }

    public void requireWorkspaceBuilder(Actor identity, String appCode) {
        requireWorkspaceBuilder(identity, appCode, cn.agentplatform.common.authority.PlanImportBinding.TEMPLATE);
    }

    public void requireDraftDebug(Actor identity, String appCode) {
        requireWorkspaceBuilder(identity, appCode, DraftDebugBinding.START);
    }

    private void requireWorkspaceBuilder(Actor identity, String appCode, String template) {
        var builderGrants = access(identity).stream().filter(row -> "BUILDER".equals(row.role())).toList();
        if (!scope(builderGrants, BUILD).allows(appCode))
            deny(identity, BUILD, "POST", template);
    }

    public void requireBuildWrite(Actor identity, String method, String template) {
        String capability = PlatformBuildRoutes.auditedCapability(method, template);
        var rows = access(identity);
        if (PlatformBuildRoutes.requiresGlobalAdmin(method, template)) {
            if (rows.stream().anyMatch(row -> "ADMIN".equals(row.role()) && row.applications().isEmpty()
                    && capability.equals(row.capability()))) return;
        } else if (scope(rows, capability).all()) return;
        deny(identity, capability, method, template);
    }

    public void requireConnectionProfileWrite(Actor identity, String template) {
        if (!"iam".equals(securityMode)) {
            identity.requireRole("ADMIN");
            return;
        }
        var current = AuthorityContext.current();
        var expected = PlatformBuildRoutes.call(PROFILE_WRITE_ROUTES, "POST", template,
                new SubjectKey(identity.tenantId(), identity.principalId()));
        if (!PlatformBuildRoutes.requiresGlobalAdmin("POST", template) || !"gateway".equals(current.caller())
                || !"PORTAL".equals(current.operation().sourceKind()) || !"PORTAL".equals(current.operation().originKind())
                || !expected.resource().equals(current.operation().resource()) || !expected.equals(current.call()))
            throw new PlatformException(403, "SYS-AUTH-403", "当前委派不能更改接入配置");
        requireBuildWrite(identity, "POST", template);
    }

    public void requireConsoleRead(Actor identity, ConsoleReadRoutes.Route route, String appCode) {
        if (ConsoleReadRoutes.FLOW_MODELS.equals(route.template())) {
            if (appCode != null && scope(identity, BUILD).allows(appCode)) return;
            deny(identity, BUILD, "GET", route.template());
        }
        for (var row : access(identity)) {
            if (ConsoleReadRoutes.workspaceAssetRead(route)) {
                if ("ADMIN".equals(row.role()) && row.page() != null && !"/runs".equals(row.page()) && route.pages().contains(row.page())
                        && row.applications().isEmpty()) return;
                if (appCode != null && ("BUILDER".equals(row.role()) || "OPERATOR".equals(row.role()))
                        && "/runs".equals(row.page())
                        && (row.applications().isEmpty() || row.applications().contains(appCode))) return;
                continue;
            }
            if (row.page() != null && route.pages().contains(row.page())
                    && (row.applications().isEmpty() || appCode != null && row.applications().contains(appCode))) return;
        }
        deny(identity, route.capability(), "GET", route.template());
    }

    private void deny(Actor identity, String capability, String method, String template) {
        db.update("""
                insert into app.platform_access_denial(tenant_id,principal_id,capability,method,
                    route_template,trace_id) values (?,?,?,?,?,?)
                """, identity.tenantId(), identity.principalId(), capability, method, template,
                TraceContextFilter.current());
        throw new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "当前平台授权不允许此操作");
    }

    private List<AccessRow> access(Actor identity) {
        return db.query("select g.platform_role,g.app_scope::text,c.capability,p.page_route " + ACTIVE_GRANTS,
                (row, index) -> new AccessRow(row.getString(1), scopeCodes(row.getString(2)),
                        row.getString(3), row.getString(4)), identity.tenantId(), identity.principalId());
    }

    private static List<String> scopeCodes(String value) {
        var codes = Json.read(value, String[].class);
        return List.of(codes);
    }

    private record AccessRow(String role, List<String> applications, String capability, String page) {}

    public record SessionAccess(String tenantId, String principalId, Set<String> roles, Set<String> globalRoles,
                                Set<String> capabilities, Set<String> pages, ApplicationScope viewScope) {
        public SessionAccess {
            roles = Set.copyOf(roles);
            globalRoles = Set.copyOf(globalRoles);
            capabilities = Set.copyOf(capabilities);
            pages = Set.copyOf(pages);
        }
    }

    public record ApplicationScope(boolean all, Set<String> codes) {
        public ApplicationScope {
            codes = Set.copyOf(codes);
        }

        public boolean allows(String code) {
            return all || (code != null && codes.contains(code));
        }
    }
}
