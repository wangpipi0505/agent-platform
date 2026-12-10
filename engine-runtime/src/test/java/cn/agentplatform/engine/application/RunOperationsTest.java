package cn.agentplatform.engine.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class RunOperationsTest {
    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsWindowBeforeReadingTheDatabase() {
        Actor actor = new Actor("tenant-a", "admin", java.util.Set.of("ADMIN"), Map.of());
        Jwt jwt =
                Jwt.withTokenValue("test")
                        .header("alg", "none")
                        .subject(actor.principalId())
                        .claim("tenant_id", actor.tenantId())
                        .claim("roles", List.of("ADMIN"))
                        .build();
        SecurityContextHolder.getContext()
                .setAuthentication(new JwtAuthenticationToken(jwt, List.of(), actor.principalId()));
        var operations = new RunOperations(mock(JdbcTemplate.class));
        var error = assertThrows(PlatformException.class, () -> operations.overview(4));
        assertEquals(400, error.status());
        assertEquals("OPS_WINDOW_INVALID", error.code());
    }

    /** U15：趋势聚合权限（ADMIN/OPERATOR 放行、其余 403）与 ≤100 点窗口校验（读库前拒绝）。 */
    @Test
    void trendGuardsRolesAndPointBudgetBeforeReadingTheDatabase() {
        var operations = new RunOperations(mock(JdbcTemplate.class));
        // USER 直调 → 403（判据 U15-04 的引擎侧闸门）。
        Jwt user =
                Jwt.withTokenValue("test")
                        .header("alg", "none")
                        .subject("u-1")
                        .claim("tenant_id", "tenant-a")
                        .claim("roles", List.of("USER"))
                        .build();
        SecurityContextHolder.getContext()
                .setAuthentication(new JwtAuthenticationToken(user, List.of(), "u-1"));
        var denied = assertThrows(PlatformException.class, () -> operations.trend(24, 7));
        assertEquals(403, denied.status());
        // OPERATOR 放行；但超出小时/天上限（49h、31d）在读库前拒绝，点数预算不破 100。
        Jwt operator =
                Jwt.withTokenValue("test")
                        .header("alg", "none")
                        .subject("op-1")
                        .claim("tenant_id", "tenant-a")
                        .claim("roles", List.of("OPERATOR"))
                        .build();
        SecurityContextHolder.getContext()
                .setAuthentication(new JwtAuthenticationToken(operator, List.of(), "op-1"));
        var hours = assertThrows(PlatformException.class, () -> operations.trend(49, 7));
        assertEquals(400, hours.status());
        assertEquals("OPS_TREND_WINDOW_INVALID", hours.code());
        var days = assertThrows(PlatformException.class, () -> operations.trend(24, 31));
        assertEquals(400, days.status());
        assertEquals("OPS_TREND_WINDOW_INVALID", days.code());
    }
}
