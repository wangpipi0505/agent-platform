package cn.agentplatform.skill.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.PlatformBuildRoutes;
import cn.agentplatform.common.authority.ResourceBinding;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.skill.application.BuiltinSkillCatalog;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;
import java.util.Map;
import java.util.Set;

class BuiltinSkillControllerTest {
    private static final Actor ACTOR = new Actor("tenant", "owner", Set.of("ADMIN"), Map.of());

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void appScopeUsesTheVerifiedPlatformBuildSubjectRoot() {
        var scope = PlatformBuildRoutes.resource(new SubjectKey(ACTOR.tenantId(), ACTOR.principalId()));
        var other = PlatformBuildRoutes.resource(new SubjectKey(ACTOR.tenantId(), "someone-else"));
        assertTrue(BuiltinSkillController.permitsApplication(ACTOR, "app", scope, "pilot"));
        assertFalse(BuiltinSkillController.permitsApplication(ACTOR, "app", other, "pilot"));
        assertFalse(BuiltinSkillController.permitsApplication(ACTOR, "engine", scope, "pilot"));
    }

    @Test
    void engineScopeMustBindTheExactAppVersion() {
        var scope = new ResourceBinding("app-version", "pilot@1", "a".repeat(64));
        assertTrue(BuiltinSkillController.permitsApplication(ACTOR, "engine", scope, "pilot"));
        assertFalse(BuiltinSkillController.permitsApplication(ACTOR, "engine", scope, "pilot-other"));
        assertFalse(BuiltinSkillController.permitsApplication(ACTOR, "app", scope, "pilot"));
        var malformed = new ResourceBinding("app-version", "pilot@1@2", "a".repeat(64));
        assertFalse(BuiltinSkillController.permitsApplication(ACTOR, "engine", malformed, "pilot"));
    }

    @Test
    void legacyAdminCannotImpersonateAnInternalServiceOrSubmitATenant() {
        var catalog = mock(BuiltinSkillCatalog.class);
        var controller = new BuiltinSkillController(catalog, "legacy");
        var token = Jwt.withTokenValue("verified-by-test").header("alg", "HS256").subject(ACTOR.principalId())
                .claim("tenant_id", ACTOR.tenantId()).claim("roles", List.of("ADMIN")).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(token));
        assertEquals(403, assertThrows(PlatformException.class, () -> controller.internal("pilot")).status());
        var payload = Json.object().put("appCode", "pilot").put("requestId", "enroll-once")
                .put("reason", "开通试点").put("tenantId", "different-tenant");
        assertEquals("INVALID_JSON", assertThrows(PlatformException.class,
                () -> controller.enroll(new MockHttpServletRequest("PUT", "/admin/builtin-skills/pilot"), payload)).code());
        verifyNoInteractions(catalog);
    }
}
