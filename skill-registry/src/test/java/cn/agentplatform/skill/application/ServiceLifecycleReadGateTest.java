package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * U14（服务管理只读门）：列表/详情读取按 V131 页矩阵放行 ADMIN+OPERATOR
 * （capability_page /services=ARRAY['ADMIN','OPERATOR']，page-access services read=operator，
 * OPERATOR 深链/菜单本已可达而列表 API 403=应放未放）；登记与处置写面仍 ADMIN-only
 * （ServiceLifecycleTest 集成用例以 ADMIN 身份覆盖）。其余角色（BUILDER/APPROVER/USER）
 * 读取 403，错误形状与既有 requireRole 一致（SYS-APP-4031）。
 */
class ServiceLifecycleReadGateTest {

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    private static Actor actorOf(String... roles) {
        return new Actor("t-local", "u14-subject", Set.of(roles), Map.of());
    }

    private static void identity(String... roles) {
        var jwt =
                Jwt.withTokenValue("verified-u14-read-gate")
                        .header("alg", "HS256")
                        .subject("u14-subject")
                        .claim("tenant_id", "t-local")
                        .claim("roles", List.of(roles))
                        .issuedAt(Instant.now())
                        .expiresAt(Instant.now().plusSeconds(300))
                        .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @Test
    void adminAndOperatorCanReadServiceViews() {
        assertTrue(ServiceLifecycle.canReadServices(actorOf("ADMIN")));
        assertTrue(ServiceLifecycle.canReadServices(actorOf("OPERATOR")));
    }

    @Test
    void otherRolesAreDeniedTheServiceReadGate() {
        assertFalse(ServiceLifecycle.canReadServices(actorOf("BUILDER")));
        assertFalse(ServiceLifecycle.canReadServices(actorOf("USER")));
        assertFalse(ServiceLifecycle.canReadServices(actorOf("APPROVER")));
        assertFalse(ServiceLifecycle.canReadServices(actorOf("BUILDER", "EDITOR")));
    }

    @Test
    void operatorCannotUseAnyAdminOnlyServiceEndpoint() {
        identity("OPERATOR");
        var service = new ServiceLifecycle(null, ".local/u14-service-logs");
        List<Runnable> operations = List.of(
                () -> service.create(Map.of()), () -> service.update("test", Map.of()),
                () -> service.delete("test", true), () -> service.start("test"),
                () -> service.stop("test", true), () -> service.restart("test", true),
                () -> service.health("test"), () -> service.logs("test", 10));
        for (var operation : operations) {
            var denied = assertThrows(PlatformException.class, operation::run);
            assertEquals(403, denied.status());
            assertEquals("SYS-APP-4031", denied.code());
        }
    }

    @Test
    void operatorIdentityPassesAndUserIdentityIsDeniedWithLegacyShape() {
        // 真实拒绝路径：USER 身份走 adminOrOperator 抛 403 SYS-APP-4031（与既有 requireRole 形状一致）
        identity("OPERATOR");
        assertDoesNotThrow(() -> new ServiceLifecycle(null, ".local/u14-service-logs").adminOrOperator());
        identity("USER");
        PlatformException denied = assertThrows(
                PlatformException.class,
                () -> new ServiceLifecycle(null, ".local/u14-service-logs").adminOrOperator());
        assertEquals(403, denied.status());
        assertEquals("SYS-APP-4031", denied.code());
    }
}
