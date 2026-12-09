package cn.agentplatform.app.application;

import cn.agentplatform.app.api.AppController;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityProperties;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.DelegationRef;
import cn.agentplatform.common.authority.OperationBinding;
import cn.agentplatform.common.authority.PlanImportBinding;
import cn.agentplatform.common.authority.ServiceCall;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.common.authority.VerifiedAuthority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class PlatformBuildEntryTest {
    private final AppService apps = mock(AppService.class);
    private final AuthorityProperties iam =
            new AuthorityProperties("iam", "app", null, null, null, null, null, false, List.of());

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void externalAdminClaimAloneCannotEditAnApplication() {
        var jwt = Jwt.withTokenValue("verified-fixture").header("alg", "RS256")
                .subject("operator").claim("tenant_id", "tenant-a").claim("roles", List.of("ADMIN")).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        var controller = new AppController(apps, mock(TemplateService.class), iam,
                new PlatformAccessService(mock(JdbcTemplate.class)));
        assertThatThrownBy(() -> controller.metadata("app-a", Map.of("name", "New name")))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status()).isEqualTo(403));
        verifyNoInteractions(apps);
    }

    @Test
    void importStillChecksCurrentSourceAccessBeforeLookingUpAnExistingReceipt() {
        var actor = new Actor("tenant-a", "builder", Set.of("USER"), Map.of());
        var jwt = Jwt.withTokenValue("verified-fixture").header("alg", "RS256")
                .subject(actor.principalId()).claim("tenant_id", actor.tenantId())
                .claim("authority_mode", "delegated").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        var subject = new SubjectKey(actor.tenantId(), actor.principalId());
        var root = PlanImportBinding.draft("target-flow");
        var now = Instant.now();
        var grant = new DelegationRef("fixture-grant", subject, now.plusSeconds(45));
        var operation = new OperationBinding("fixture-import", "PORTAL", "PORTAL", now,
                now.plusSeconds(30), grant.value(), subject, root, root.versionDigest());
        var call = new ServiceCall("app", PlanImportBinding.WRITE, root);
        var verified = new VerifiedAuthority(actor, "engine", call, grant, "v1", now,
                now.plusSeconds(10), "decision", operation);
        var access = mock(PlatformAccessService.class);
        doThrow(new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "source denied"))
                .when(access).require(actor, PlatformAccessService.VIEW, "source-flow");
        var controller = new AppController(apps, mock(TemplateService.class), iam, access);
        try (var frame = AuthorityContext.bind(verified)) {
            assertThatThrownBy(() -> controller.importPlan("target-flow",
                    Json.read("{\"sourceAppCode\":\"source-flow\",\"requestId\":\"existing\"}")))
                    .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status()).isEqualTo(403));
            verify(access).requireWorkspaceBuilder(actor, "target-flow");
            verify(access).require(actor, PlatformAccessService.VIEW, "source-flow");
            verifyNoInteractions(apps);
        }
    }
}
