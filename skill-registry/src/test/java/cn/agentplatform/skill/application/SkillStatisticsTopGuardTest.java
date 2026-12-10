package cn.agentplatform.skill.application;

import cn.agentplatform.common.PlatformException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** U15：技能 TopN 聚合的票据面+角色+窗口守卫（全部在触碰数据库前拒绝）。 */
class SkillStatisticsTopGuardTest {
    private SkillStatistics statistics() {
        return new SkillStatistics(mock(JdbcTemplate.class), mock(PlatformTransactionManager.class));
    }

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
        // 用户票据（无 SERVICE）：即使 ADMIN 也拒绝——该投影只服务统计页的服务间读取。
        login("tenant-a", "admin-1", List.of("ADMIN"));
        var denied = assertThrows(PlatformException.class, () -> statistics().top(null, null, null));
        assertEquals(403, denied.status());
        // USER 直调 → 403（判据 U15-04）。
        login("tenant-a", "u-1", List.of("USER"));
        denied = assertThrows(PlatformException.class, () -> statistics().top(null, null, null));
        assertEquals(403, denied.status());
    }

    @Test
    void rejectsInvalidWindowBeforeReadingTheDatabase() {
        // SERVICE+OPERATOR 放行权限，但 from 在 to 之后 → 400（不触库）。
        login("tenant-a", "svc", List.of("SERVICE", "OPERATOR"));
        var invalid =
                assertThrows(
                        PlatformException.class,
                        () -> statistics().top("2027-01-01T00:00:00Z", "2026-01-01T00:00:00Z", null));
        assertEquals(400, invalid.status());
    }
}
