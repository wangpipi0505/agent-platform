package cn.agentplatform.model.infra;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** U15：按模型条目用量聚合的票据面+角色+窗口守卫。 */
class ModelStatisticsByEntryGuardTest {
    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void login(String tenant, String principal, List<String> roles) {
        Jwt jwt =
                Jwt.withTokenValue("test")
                        .header("alg", "none")
                        .subject(principal)
                        .claim("tenant_id", tenant)
                        .claim("roles", roles)
                        .build();
        SecurityContextHolder.getContext()
                .setAuthentication(new JwtAuthenticationToken(jwt, List.of(), principal));
    }

    @Test
    void rejectsNonServiceAndNonOperatorRoles() {
        var statistics = new ModelStatistics(mock(JdbcTemplate.class));
        // 用户票据（无 SERVICE）：即使 ADMIN 也拒绝。
        login("tenant-a", "admin-1", List.of("ADMIN"));
        var denied =
                assertThrows(PlatformException.class, () -> statistics.byEntry(30, Actor.current()));
        assertEquals(403, denied.status());
        // USER 直调 → 403（判据 U15-04）。
        login("tenant-a", "u-1", List.of("USER"));
        denied = assertThrows(PlatformException.class, () -> statistics.byEntry(30, Actor.current()));
        assertEquals(403, denied.status());
    }

    /** 窗口夹取到 1-30 天：点数预算（≤100 行）不因入参越界而放大。 */
    @Test
    void clampsWindowIntoPointBudget() {
        assertEquals(30, ModelStatistics.clampDays(90));
        assertEquals(1, ModelStatistics.clampDays(0));
        assertEquals(7, ModelStatistics.clampDays(7));
    }
}
