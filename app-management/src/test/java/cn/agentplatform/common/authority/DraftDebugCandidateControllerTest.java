package cn.agentplatform.common.authority;

import cn.agentplatform.app.api.DraftDebugCandidateController;
import cn.agentplatform.app.application.AppService;
import cn.agentplatform.app.application.PlatformAccessService;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DraftDebugCandidateControllerTest {
    private static final Actor BUILDER = new Actor("tenant-a", "builder", Set.of("BUILDER"), Map.of());
    private static final String CODE = "sample-flow";
    private static final String HASH = "a".repeat(64);
    private static final long REV = 7;

    private final AppService apps = mock(AppService.class);
    private final PlatformAccessService access = mock(PlatformAccessService.class);
    private final DraftDebugCandidateController controller = new DraftDebugCandidateController(apps, access);

    @Test
    void gatewayChecksOnlyCurrentWorkspaceAndCandidateIdentity() {
        when(apps.get(CODE)).thenReturn(draft("FLOW", REV));
        try (var proof = proof(BUILDER, "gateway", DraftDebugBinding.ACCESS_ACTION, "PORTAL", root(CODE, REV))) {
            var data = Json.tree(controller.access(Json.tree(Map.of(
                    "appCode", CODE, "draftRev", REV, "candidateSha256", HASH)))).path("data");
            assertThat(data.path("allowed").asBoolean()).isTrue();
            assertThat(data.path("tenantId").asText()).isEqualTo("tenant-a");
            assertThat(data.path("principalId").asText()).isEqualTo("builder");
            assertThat(data.has("definition")).isFalse();
        }
        verify(access).requireDraftDebug(BUILDER, CODE);
        verify(apps).get(CODE);
        verifyNoMoreInteractions(apps);
    }

    @Test
    void publishedEvaluationCrossApplicationAndNonBuilderProofsCannotRead() {
        try (var frame = proof(BUILDER, "engine", DraftDebugBinding.READ_ACTION, "PORTAL", root("other-flow", REV))) {
            forbidden(() -> controller.read(CODE, request(CODE, REV)));
        }
        var evaluationRoot = new ResourceBinding("evaluation-candidate", CODE + "@" + REV, HASH);
        try (var frame = proof(BUILDER, "engine", DraftDebugBinding.READ_ACTION, "PORTAL", evaluationRoot)) {
            forbidden(() -> controller.read(CODE, request(CODE, REV)));
        }
        try (var frame = proof(BUILDER, "gateway", DraftDebugBinding.READ_ACTION, "PORTAL", root(CODE, REV))) {
            forbidden(() -> controller.read(CODE, request(CODE, REV)));
        }
        try (var frame = proof(BUILDER, "engine", DraftDebugBinding.READ_ACTION, "DELEGATED", root(CODE, REV))) {
            forbidden(() -> controller.read(CODE, request(CODE, REV)));
        }
        verifyNoInteractions(access, apps);

        var user = new Actor("tenant-a", "readonly", Set.of("USER"), Map.of());
        doThrow(new PlatformException(403, "PLATFORM_CAPABILITY_DENIED", "workspace builder required"))
                .when(access).requireDraftDebug(user, CODE);
        try (var frame = proof(user, "engine", DraftDebugBinding.READ_ACTION, "PORTAL", root(CODE, REV))) {
            forbidden(() -> controller.read(CODE, request(CODE, REV)));
        }
        verifyNoInteractions(apps);
    }

    @Test
    void staleOrNonFlowDraftNeverProducesFrozenPayload() {
        when(apps.get(CODE)).thenReturn(draft("FLOW", REV + 1), draft("CHAT", REV));
        try (var frame = proof(BUILDER, "engine", DraftDebugBinding.READ_ACTION, "PORTAL", root(CODE, REV))) {
            assertThatThrownBy(() -> controller.read(CODE, request(CODE, REV)))
                    .isInstanceOfSatisfying(PlatformException.class, error -> {
                        assertThat(error.status()).isEqualTo(409);
                        assertThat(error.code()).isEqualTo("DRAFT_DEBUG_CANDIDATE_STALE");
                    });
        }
        try (var frame = proof(BUILDER, "engine", DraftDebugBinding.READ_ACTION, "PORTAL", root(CODE, REV))) {
            assertThatThrownBy(() -> controller.read(CODE, request(CODE, REV)))
                    .isInstanceOfSatisfying(PlatformException.class, error ->
                            assertThat(error.code()).isEqualTo("DRAFT_DEBUG_FLOW_REQUIRED"));
        }
        org.mockito.Mockito.verify(apps, org.mockito.Mockito.times(2)).get(CODE);
        verifyNoMoreInteractions(apps);
    }

    @Test
    void engineReceivesOnlyExactFrozenFlowCandidate() {
        when(apps.get(CODE)).thenReturn(draft("FLOW", REV));
        when(apps.frozenCandidate(CODE, REV, HASH)).thenReturn(Map.of(
                "type", "FLOW", "appCode", CODE, "draftRev", REV, "candidateSha256", HASH,
                "config", Map.of(), "definition", Map.of("entry", "start")));
        try (var frame = proof(BUILDER, "engine", DraftDebugBinding.READ_ACTION, "PORTAL", root(CODE, REV))) {
            var snapshot = Json.tree(controller.read(CODE, request(CODE, REV))).path("data");
            assertThat(snapshot.path("draftRev").asLong()).isEqualTo(REV);
            assertThat(snapshot.path("candidateSha256").asText()).isEqualTo(HASH);
            assertThat(snapshot.path("definition").path("entry").asText()).isEqualTo("start");
        }
        verify(access).requireDraftDebug(BUILDER, CODE);
        verify(apps).frozenCandidate(CODE, REV, HASH);
    }

    @Test
    void appReadRejectsExtraAndDuplicateSelectorsBeforeAnyBusinessLookup() {
        for (String tail : new String[]{"&draftRev=8", "&tenantId=another"}) {
            var request = request(CODE, REV);
            request.setQueryString(request.getQueryString() + tail);
            try (var frame = proof(BUILDER, "engine", DraftDebugBinding.READ_ACTION, "PORTAL", root(CODE, REV))) {
                assertThatThrownBy(() -> controller.read(CODE, request))
                        .isInstanceOfSatisfying(PlatformException.class, error ->
                                assertThat(error.code()).isEqualTo("DRAFT_DEBUG_REQUEST_INVALID"));
            }
        }
        verifyNoInteractions(access, apps);
    }

    private static Map<String, Object> draft(String type, long rev) {
        return Map.of("type", type, "code", CODE, "draftRev", rev, "candidateSha256", HASH);
    }

    private static MockHttpServletRequest request(String code, long rev) {
        var request = new MockHttpServletRequest("GET", "/internal/apps/" + code + "/draft-debug-candidate");
        request.setQueryString("draftRev=" + rev + "&candidateSha256=" + HASH);
        return request;
    }

    private static void forbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(PlatformException.class, error ->
                assertThat(error.status()).isEqualTo(403));
    }

    private static ResourceBinding root(String code, long rev) {
        return new ResourceBinding("draft-debug-candidate", code + "@" + rev, HASH);
    }

    private static AuthorityContext proof(Actor actor, String caller, String action, String source, ResourceBinding root) {
        var now = Instant.now();
        var owner = new SubjectKey(actor.tenantId(), actor.principalId());
        var grant = new DelegationRef("fixture-draft-debug", owner, now.plusSeconds(45));
        var operation = new OperationBinding("fixture-draft-debug-op", source, "PORTAL", now,
                now.plusSeconds(30), grant.value(), owner, root, root.versionDigest());
        var verified = new VerifiedAuthority(actor, caller, new ServiceCall("app", action, root),
                grant, "v1", now, now.plusSeconds(10), "decision", operation);
        return AuthorityContext.bind(verified, () -> verified);
    }
}

