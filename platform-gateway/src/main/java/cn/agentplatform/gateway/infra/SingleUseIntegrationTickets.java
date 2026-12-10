package cn.agentplatform.gateway.infra;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.gateway.domain.IntegrationRateLimit;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.sql.Timestamp;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Consume the verified source once per external request, before any IAM exchanges or forwarding. */
@Component
public final class SingleUseIntegrationTickets implements WebMvcConfigurer, HandlerInterceptor {
    private static final String CONSUMED = SingleUseIntegrationTickets.class.getName() + ".consumed";
    private final JdbcTemplate db;

    public SingleUseIntegrationTickets(JdbcTemplate db) {
        this.db = db;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/v1/**", "/admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)
                || !"integration".equals(jwt.getClaimAsString("token_use"))) return true;
        // Direct ApiKey authentication mints a private token for this request only.
        if (Boolean.TRUE.equals(request.getAttribute(IntegrationRateLimit.METERED_ATTRIBUTE))) return true;
        String issuer = jwt.getClaimAsString("iss");
        if (issuer == null || issuer.isBlank() || jwt.getId() == null || jwt.getId().isBlank()
                || jwt.getExpiresAt() == null) throw expired();

        String fingerprint = Digest.sha256(issuer + "\n" + jwt.getId());
        // MVC may invoke preHandle again when resuming the same asynchronous request.
        if (request.getDispatcherType() == DispatcherType.ASYNC
                && fingerprint.equals(request.getAttribute(CONSUMED))) return true;

        // Commit before dispatch. Even a downstream failure needs a new ticket. PostgreSQL
        // arbitrates concurrent gateways and checks expiry against the same clock used for GC.
        try {
            int inserted = db.update("""
                    WITH expired AS (
                        DELETE FROM gateway.used_integration_ticket WHERE fingerprint IN (
                            SELECT fingerprint FROM gateway.used_integration_ticket
                            WHERE expires_at <= statement_timestamp()
                            ORDER BY expires_at LIMIT 64 FOR UPDATE SKIP LOCKED
                        )
                    )
                    INSERT INTO gateway.used_integration_ticket(fingerprint, expires_at)
                    SELECT ?, expiry FROM (VALUES (CAST(? AS timestamptz))) AS ticket(expiry)
                    WHERE expiry > statement_timestamp()
                    ON CONFLICT (fingerprint) DO NOTHING
                    """, fingerprint, Timestamp.from(jwt.getExpiresAt()));
            if (inserted != 1) throw expired();
            request.setAttribute(CONSUMED, fingerprint);
        } catch (DataAccessException unavailable) {
            throw new PlatformException(503, "INTEGRATION_IDENTITY_PROVIDER_UNAVAILABLE",
                    "暂时无法核销集成票据，请重新出票后重试");
        }
        return true;
    }

    private static PlatformException expired() {
        return new PlatformException(401, "INTEGRATION_TICKET_EXPIRED", "集成票据已使用或过期，请重新出票");
    }
}
