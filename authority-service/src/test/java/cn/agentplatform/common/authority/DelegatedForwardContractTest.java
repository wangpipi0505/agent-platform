package cn.agentplatform.common.authority;

import cn.agentplatform.authority.AuthorityApplication;
import cn.agentplatform.authority.AuthorityTestSupport;
import cn.agentplatform.authority.DelegatedTestSupport;
import cn.agentplatform.authority.TestJwt;
import cn.agentplatform.common.Json;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * EX-42 的两跳端到端：用平台自己的 {@link HttpCurrentAuthorityClient}（不是 mock）先 {@code authorize}
 * 再 {@code forward}，最后逐字段核对下游票据的 claims。
 *
 * <p>两跳的起点是 {@link DelegatedTickets} 造的 delegated 票（M2 的输入形态），不是 portal 令牌——
 * 平台真实链路里 {@code ServiceAuthorization} 拿到的就是这张票。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AuthorityApplication.class,
        properties = {
                AuthorityTestSupport.P_ISSUER,
                AuthorityTestSupport.P_KID,
                AuthorityTestSupport.P_KEY,
                AuthorityTestSupport.P_GATEWAY,
                AuthorityTestSupport.P_APP,
                DelegatedTestSupport.P_ENGINE,
                "agent.authority.clients.skill=docx-fixture-skill-client",
                DelegatedTestSupport.P_DELEGATION_ON})
class DelegatedForwardContractTest extends DelegatedTestSupport {

    @Test
    void documentSelectionTicketBindsDraftAndModelRequestToTheAcceptanceParent() {
        var subject = new SubjectKey(DelegatedTickets.TENANT_ID, DelegatedTickets.SUBJECT);
        var root = PlatformBuildRoutes.resource(subject);
        var parent = new ServiceCall(SKILL, DocumentSkillSelection.ACCEPTANCE_ACTION, root);
        var draft = new DocumentToolkitPreview(DocumentToolkitInvocation.DOCX_READ, 19L, "sha256:" + "4".repeat(64));
        var body = Json.tree(Map.of("modelEntryId", 4, "messages", List.of(Map.of("role", "user", "content", "read a document"))));
        var selection = DocumentSkillSelection.bind(draft, body);
        try (HttpCurrentAuthorityClient skill = client(SKILL, "env:AGENT_SECRET_IAM_SKILL_CLIENT", "docx-fixture-skill-client")) {
            var current = skill.authorize(DelegatedTickets.bootstrap(keys, parent, GATEWAY), parent);
            var ticket = skill.forwardDocumentSelection(current, selection);
            var claims = TestJwt.verifiedClaims(ticket.value(), "at+jwt", publishedKey());
            assertThat(claims.path("aud").asText()).isEqualTo("urn:agent-platform:service:model");
            assertThat(claims.path("resource")).isEqualTo(claims.at("/operation/resource"));
            assertThat(DocumentSkillSelection.from(claims.path(DocumentSkillSelection.FIELD))).isEqualTo(selection);

            var wrongParent = new ServiceCall(SKILL, DocumentToolkitPreview.DRAFT_ACTION, root);
            var preview = skill.authorize(DelegatedTickets.bootstrap(keys, wrongParent, GATEWAY), wrongParent);
            var request = Map.of("operation", "forward", "nonce", "selection-wrong-parent", "target", "model",
                    "action", DocumentSkillSelection.MODEL_ACTION, "decision_id", preview.decisionId(),
                    "grant_ref", preview.delegation().value(), "operation_id", preview.operation().operationId(),
                    "resource", Map.of("kind", root.kind(), "id", root.id(), "version_digest", root.versionDigest()),
                    DocumentSkillSelection.FIELD, selection.specification());
            assertThat(postJson("/oauth/token", basic(SKILL, "docx-fixture-skill-client"), Json.write(request)).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    void draftPreviewIsBoundToCurrentPortalBuildAuthorityAndCannotIssueWrite() {
        var subject = new SubjectKey(DelegatedTickets.TENANT_ID, DelegatedTickets.SUBJECT);
        var root = PlatformBuildRoutes.resource(subject);
        var parent = new ServiceCall(SKILL, DocumentToolkitPreview.DRAFT_ACTION, root);
        var preview = new DocumentToolkitPreview(DocumentToolkitInvocation.DOCX_WRITE, 17L, "sha256:" + "3".repeat(64));
        try (HttpCurrentAuthorityClient skill = client(SKILL, "env:AGENT_SECRET_IAM_SKILL_CLIENT", "docx-fixture-skill-client")) {
            var authority = skill.authorize(DelegatedTickets.bootstrap(keys, parent, GATEWAY), parent);
            for (String action : List.of(DocumentToolkitPreview.ACTION, DocumentToolkitPreview.APPROVED_CONNECTION_ACTION)) {
                var ticket = skill.forwardDocumentPreview(authority, action, preview);
                var claims = TestJwt.verifiedClaims(ticket.value(), "at+jwt", publishedKey());
                assertThat(claims.path("scope").asText()).isEqualTo(action);
                assertThat(claims.path("resource")).isEqualTo(claims.at("/operation/resource"));
                assertThat(claims.has(DocumentToolkitInvocation.FIELD)).isFalse();
                assertThat(DocumentToolkitPreview.verify(claims.path(DocumentToolkitPreview.FIELD), subject,
                        authority.operation().operationId())).isEqualTo(preview);
            }

            String nonce = "preview-denied-write";
            var original = new DocumentToolkitInvocation("r_" + "0".repeat(32), 71, 17,
                    DocumentToolkitInvocation.DOCX_WRITE, preview.contractSha256(), "8".repeat(64), Instant.now().getEpochSecond());
            var write = Map.of("operation", "forward", "nonce", nonce, "target", DocumentToolkitInvocation.TARGET,
                    "action", DocumentToolkitInvocation.WRITE, "decision_id", authority.decisionId(),
                    "grant_ref", authority.delegation().value(), "operation_id", authority.operation().operationId(),
                    "resource", Map.of("kind", root.kind(), "id", root.id(), "version_digest", root.versionDigest()),
                    DocumentToolkitInvocation.FIELD, original.request());
            assertThat(postJson("/oauth/token", basic(SKILL, "docx-fixture-skill-client"), Json.write(write)).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    void formatPreviewKeepsItsOwnActionAndFrozenDraft() {
        var subject = new SubjectKey(DelegatedTickets.TENANT_ID, DelegatedTickets.SUBJECT);
        var root = PlatformBuildRoutes.resource(subject);
        var parent = new ServiceCall(SKILL, DocumentToolkitPreview.DRAFT_ACTION, root);
        var preview = new DocumentToolkitPreview("doc_xlsx_write", 21L, "sha256:" + "6".repeat(64));
        try (HttpCurrentAuthorityClient skill = client(SKILL, "env:AGENT_SECRET_IAM_SKILL_CLIENT", "docx-fixture-skill-client")) {
            var authority = skill.authorize(DelegatedTickets.bootstrap(keys, parent, GATEWAY), parent);
            var ticket = skill.forwardDocumentPreview(authority, DocumentToolkitPreview.FORMAT_ACTION, preview);
            var claims = TestJwt.verifiedClaims(ticket.value(), "at+jwt", publishedKey());
            assertThat(claims.path("scope").asText()).isEqualTo(DocumentToolkitPreview.FORMAT_ACTION);
            assertThat(claims.has(DocumentToolkitInvocation.FIELD)).isFalse();
            assertThat(DocumentToolkitPreview.verify(claims.path(DocumentToolkitPreview.FIELD), subject,
                    authority.operation().operationId())).isEqualTo(preview);

            var wrongFormat = Map.of("operation", "forward", "nonce", "format-preview-wrong-action",
                    "target", DocumentToolkitInvocation.TARGET, "action", DocumentToolkitPreview.ACTION,
                    "decision_id", authority.decisionId(), "grant_ref", authority.delegation().value(),
                    "operation_id", authority.operation().operationId(),
                    "resource", Map.of("kind", root.kind(), "id", root.id(), "version_digest", root.versionDigest()),
                    DocumentToolkitPreview.FIELD, preview.request());
            assertThat(postJson("/oauth/token", basic(SKILL, "docx-fixture-skill-client"), Json.write(wrongFormat))
                    .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    void documentForwardKeepsParentResourceAndSignsOnlyTheOriginalInvocation() {
        var root = new ResourceBinding("app-version", "documents@1", "4".repeat(64));
        var parent = new ServiceCall(SKILL, "skill.execute", root);
        var invocation = new DocumentToolkitInvocation("r_" + "0".repeat(32), 71, 12,
                DocumentToolkitInvocation.DOCX_WRITE, "sha256:" + "2".repeat(64), "3".repeat(64),
                Instant.now().minusSeconds(2).getEpochSecond());
        try (HttpCurrentAuthorityClient skill = client(SKILL, "env:AGENT_SECRET_IAM_SKILL_CLIENT", "docx-fixture-skill-client")) {
            var authority = skill.authorize(DelegatedTickets.bootstrap(keys, parent, ENGINE), parent);
            var ticket = skill.forwardDocument(authority, DocumentToolkitInvocation.WRITE, invocation);
            var claims = TestJwt.verifiedClaims(ticket.value(), "at+jwt", publishedKey());
            assertThat(claims.path("aud").asText()).isEqualTo("urn:agent-platform:service:doc-toolkit");
            assertThat(claims.path("resource")).isEqualTo(claims.at("/operation/resource"));
            assertThat(Json.canonical(claims.path(DocumentToolkitInvocation.FIELD)))
                    .isEqualTo(Json.canonical(invocation.claims(authority.delegation().subject(), root)));
            assertThat(claims.path("exp").asLong()).isLessThanOrEqualTo(authority.operation().expiresAt().getEpochSecond());

            var request = new LinkedHashMap<String, Object>();
            request.put("operation", "forward");
            request.put("target", DocumentToolkitInvocation.TARGET);
            request.put("action", DocumentToolkitInvocation.WRITE);
            request.put("nonce", "document-cross-resource");
            request.put("resource", Map.of("kind", "app-version", "id", "documents@2", "version_digest", root.versionDigest()));
            request.put("decision_id", authority.decisionId());
            request.put("grant_ref", authority.delegation().value());
            request.put("operation_id", authority.operation().operationId());
            request.put(DocumentToolkitInvocation.FIELD, invocation.request());
            var denied = postJson("/oauth/token", basic(SKILL, "docx-fixture-skill-client"), Json.write(request));
            assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

            var recovery = new ServiceCall(SKILL, DocumentToolkitInvocation.RECONCILE, root);
            var receiptParent = skill.authorize(DelegatedTickets.bootstrap(keys, recovery, ENGINE), recovery);
            request.put("resource", claims.path("resource"));
            request.put("decision_id", receiptParent.decisionId());
            request.put("grant_ref", receiptParent.delegation().value());
            request.put("operation_id", receiptParent.operation().operationId());
            request.put("nonce", "document-recovery-write");
            var deniedWrite = postJson("/oauth/token", basic(SKILL, "docx-fixture-skill-client"), Json.write(request));
            assertThat(deniedWrite.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            var query = skill.forwardDocument(receiptParent, DocumentToolkitInvocation.RECEIPT, invocation);
            assertThat(TestJwt.verifiedClaims(query.value(), "at+jwt", publishedKey())
                    .path(DocumentToolkitInvocation.FIELD)).isEqualTo(claims.path(DocumentToolkitInvocation.FIELD));
        }
    }

    @Test
    void delegatedTicketIsAuthorizedThenForwardedToTheNextTarget() {
        ServiceCall call = call(ENGINE, FIRST_ACTION);
        ServiceCall next = call(SKILL, NEXT_ACTION);
        String bootstrap = DelegatedTickets.bootstrap(keys, call, GATEWAY);
        ListAppender<ILoggingEvent> audit = attachAudit();

        VerifiedAuthority authority;
        ServiceTicket forwarded;
        try (HttpCurrentAuthorityClient engine = client(ENGINE, ENGINE_SECRET_REF, ENGINE_SECRET)) {
            authority = engine.authorize(bootstrap, call);
            forwarded = engine.forward(authority, next);
        }

        assertThat(authority.decisionId()).isNotBlank();
        assertThat(authority.call()).isEqualTo(call);
        assertThat(authority.actor().principalId()).isEqualTo(DelegatedTickets.SUBJECT);
        assertThat(authority.expiresAt()).isAfter(Instant.now());
        assertThat(authority.delegation().value()).isEqualTo(DelegatedTickets.GRANT_REF);

        assertThat(forwarded.value()).isNotBlank();
        assertThat(forwarded.expiresAt()).isAfter(Instant.now());
        JsonNode claims = TestJwt.verifiedClaims(forwarded.value(), "at+jwt", publishedKey());
        assertThat(claims.get("aud").asText()).isEqualTo("urn:agent-platform:service:" + SKILL);
        assertThat(claims.get("caller").asText()).isEqualTo(ENGINE);
        assertThat(claims.get("client_id").asText()).isEqualTo(ENGINE);
        assertThat(claims.get("scope").asText()).isEqualTo(NEXT_ACTION);
        assertThat(claims.get("target").asText()).isEqualTo(SKILL);
        assertThat(claims.get("authority_mode").asText()).isEqualTo("delegated");
        assertThat(claims.get("tenant_id").asText()).isEqualTo(DelegatedTickets.TENANT_ID);
        assertThat(claims.get("sub").asText()).isEqualTo(DelegatedTickets.SUBJECT);
        assertThat(claims.get("grant_ref").asText()).isEqualTo(DelegatedTickets.GRANT_REF);
        assertThat(claims.get("authorization_version").asText())
                .isEqualTo(DelegatedTickets.AUTHORIZATION_VERSION);
        assertThat(claims.get("operation").get("operation_id").asText())
                .isEqualTo(DelegatedTickets.OPERATION_ID);
        assertThat(claims.get("exp").asLong() - claims.get("iat").asLong()).isBetween(1L, 60L);
        assertThat(claims.get("exp").asLong())
                .isLessThanOrEqualTo(claims.get("grant_expires_at").asLong());

        // 审计要能复盘两跳，但绝不能落令牌原文（JWS 段以 eyJ 开头）。
        List<String> lines = auditLines(audit);
        assertThat(lines).anyMatch(line -> line.contains("operation=authorize") && line.contains("outcome=permit"));
        assertThat(lines).anyMatch(line -> line.contains("operation=forward") && line.contains("outcome=permit"));
        assertThat(lines).noneMatch(line -> line.contains("eyJ"));
    }

    @Test
    void forwardingToATargetWithoutADelegatedRowIsEscalation() {
        ServiceCall call = call(ENGINE, FIRST_ACTION);
        String bootstrap = DelegatedTickets.bootstrap(keys, call, GATEWAY);
        ListAppender<ILoggingEvent> audit = attachAudit();

        JsonNode decision = authorize(bootstrap, call, "escalate");
        ResponseEntity<JsonNode> denied = postForward(decision, call("model", FIRST_ACTION), "escalate-2");

        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(denied.getBody().get("code").asText()).isEqualTo("SYS-AUTH-403");
        assertThat(auditLines(audit)).anyMatch(line -> line.contains("reason=FORWARD_ESCALATION"));
    }

    @Test
    void delegatedTicketCannotBeRedeemedAsAWorkloadTicket() {
        ServiceCall call = call(ENGINE, FIRST_ACTION);
        String bootstrap = DelegatedTickets.bootstrap(keys, call, GATEWAY);
        ListAppender<ILoggingEvent> audit = attachAudit();

        ResponseEntity<JsonNode> denied = postJson("/internal/authorize", basic(ENGINE, ENGINE_SECRET),
                body("authorize_workload", call, "delegated-as-workload", Map.of("service_ticket", bootstrap)));

        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(denied.getBody().get("code").asText()).isEqualTo("SYS-AUTH-403");
        assertThat(auditLines(audit)).anyMatch(line -> line.contains("authority_mode != workload"));
    }

    @Test
    void authorizeRejectsAnActionThatTheRouteDirectoryDoesNotRegister() {
        ServiceCall unregistered = call(ENGINE, "run.wake");
        String bootstrap = DelegatedTickets.bootstrap(keys, unregistered, GATEWAY);
        ListAppender<ILoggingEvent> audit = attachAudit();

        ResponseEntity<JsonNode> denied = postJson("/internal/authorize", basic(ENGINE, ENGINE_SECRET),
                body("authorize", unregistered, "unregistered-route", Map.of("service_ticket", bootstrap)));

        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(denied.getBody().get("code").asText()).isEqualTo("SYS-AUTH-403");
        assertThat(auditLines(audit)).anyMatch(line -> line.contains("ROUTE_NOT_REGISTERED"));
    }

    private HttpCurrentAuthorityClient client(String service, String secretRef, String secret) {
        AuthorityProperties config = config(service, secretRef);
        WorkloadCredentialResolver credentials = new WorkloadCredentialResolver(config, ref -> secret, true);
        return new HttpCurrentAuthorityClient(config, Clock.systemUTC(), credentials, true);
    }

    private AuthorityProperties config(String service, String secretRef) {
        return new AuthorityProperties("iam", service, null,
                new AuthorityProperties.Authority(
                        ISSUER,
                        url("/.well-known/jwks.json"),
                        url("/oauth/token"),
                        url("/internal/authorize"),
                        service,
                        secretRef,
                        "RS256",
                        "urn:agent-platform:service:" + service,
                        60,
                        5,
                        1000,
                        2000),
                null, null, null, false, null);
    }
}
