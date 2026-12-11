package cn.agentplatform.gateway.api;

import cn.agentplatform.common.PlatformException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Check the local password account before dispatch or downstream service-ticket issuance. */
@Component
public final class LocalAccountAuthority implements WebMvcConfigurer, HandlerInterceptor {
    private static final String ACCOUNT =
            "select status,source,roles from gateway.account_mapping where tenant_id=? and principal_id=?";
    private final JdbcTemplate db;

    public LocalAccountAuthority(JdbcTemplate db) {
        this.db = db;
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).excludePathPatterns("/auth/login", "/auth/dev-token");
    }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)
                || !"HS256".equals(jwt.getHeaders().get("alg"))
                || !"user".equals(jwt.getClaimAsString("token_use"))) return true;

        String source = jwt.getClaimAsString("login_source");
        if ("development".equals(source)) return true;
        if (source == null && !couldBeLegacyLocalLogin(jwt)) return true;
        List<Map<String, Object>> rows;
        try {
            String tenant = jwt.getClaimAsString("tenant_id");
            String principal = jwt.getSubject();
            if (source == null) {
                // Old password tickets have no row id. Never union aliases or choose an active alias.
                rows = db.queryForList(ACCOUNT + " limit 2", tenant, principal);
                if (rows.size() != 1) throw loginRequired();
            } else {
                if (!"local".equals(source)) throw loginRequired();
                long id = Long.parseLong(jwt.getClaimAsString("local_account_id"));
                rows = db.queryForList(ACCOUNT + " and id=?", tenant, principal, id);
            }
        } catch (NumberFormatException invalid) {
            throw loginRequired();
        } catch (DataAccessException unavailable) {
            throw new PlatformException(503, "LOCAL_ACCOUNT_UNAVAILABLE", "暂时无法核对账户权限");
        }
        if (rows.isEmpty() || !"ACTIVE".equals(rows.getFirst().get("status"))
                || !"LOCAL".equals(rows.getFirst().get("source"))) {
            throw denied("LOCAL_ACCOUNT_REVOKED", "本地账户已失效，请重新登录");
        }
        var issuedRoles = jwt.getClaimAsStringList("roles");
        if (issuedRoles == null || issuedRoles.isEmpty()
                || !roles((String) rows.getFirst().get("roles")).containsAll(issuedRoles))
            throw denied("LOCAL_ACCOUNT_ROLES_CHANGED", "账户权限已调整，请重新登录");
        return true;
    }

    // The former /auth/login always issued exactly one hour and this fixed attribute set.
    private static boolean couldBeLegacyLocalLogin(Jwt jwt) {
        return jwt.getIssuedAt() != null && jwt.getExpiresAt() != null
                && Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt()).equals(Duration.ofHours(1))
                && Map.of("region", List.of("LOCAL")).equals(jwt.getClaims().get("attributes"));
    }

    static Set<String> roles(String csv) {
        return Arrays.stream(csv.split(",")).map(String::trim).filter(role -> !role.isEmpty())
                .collect(Collectors.toSet());
    }

    private static PlatformException loginRequired() {
        return new PlatformException(401, "LOCAL_LOGIN_REQUIRED", "请重新登录以确认当前账户");
    }

    private static PlatformException denied(String code, String message) {
        LoggerFactory.getLogger(LocalAccountAuthority.class).warn("本地账户权限核对拒绝 code={} traceId={}",
                code, cn.agentplatform.common.TraceContextFilter.current());
        return new PlatformException(403, code, message);
    }
}
