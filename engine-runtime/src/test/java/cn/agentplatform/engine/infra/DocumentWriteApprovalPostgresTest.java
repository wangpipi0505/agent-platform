package cn.agentplatform.engine.infra;

import static org.assertj.core.api.Assertions.*;

import cn.agentplatform.common.*;
import cn.agentplatform.common.authority.*;
import cn.agentplatform.common.authority.HttpCurrentAuthorityClient.RetainedAuthorization;
import cn.agentplatform.engine.api.ConfirmationCenterController;
import cn.agentplatform.engine.api.ToolCallController;
import cn.agentplatform.engine.application.*;
import cn.agentplatform.engine.domain.PlanSkill;
import cn.agentplatform.engine.domain.RunDispatch.Queue;
import cn.agentplatform.engine.infra.PortalRuntimeAccess.Grant;
import cn.agentplatform.engine.infra.PortalRuntimeAccess.Scope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.context.request.*;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

class DocumentWriteApprovalPostgresTest {
    private static final String APP = "app-a";
    private static final String TOOL = DocumentToolkitInvocation.DOCX_WRITE;
    private static final Actor ALICE = RunAuthorityFixture.actor(Set.of("A", "B"));
    private static final Actor BOB = new Actor("tenant-a", "bob", Set.of("APPROVER"),
            Map.of("region", Set.of("A"), "dataLabels", Set.of("restricted")));
    private static final Grant APP_APPROVER = new Grant(Map.of(), new Scope(false, Set.of(APP)));
    private static final Grant WRONG_APP = new Grant(Map.of(), new Scope(false, Set.of("app-b")));

    @ParameterizedTest
    @ValueSource(strings = { "doc_docx_write", "doc_xlsx_write" })
    void independentReviewerResumesSameCallUnderFreshAttemptAndRecordsExactlyOneOutbound(String skillCode) throws Exception {
        try (var test = new Candidate(false, false, skillCode)) {
            test.tick();
            var row = test.onlyPending();
            long call = ((Number) row.get("callId")).longValue();
            long waitingAttempt = test.callAttempt();
            String originalIdempotency = test.callValue("idempotency_key");
            assertThat(test.runStatus()).isEqualTo("WAITING_APPROVAL");
            assertThat(test.callValue("status")).isEqualTo("REGISTERED");
            assertThat(test.skill.outbound.get()).isZero();
            assertThat(test.skill.factReads.get()).isZero();
            assertThat(test.skill.beforeApprovalDenied.get()).isEqualTo(1);
            assertThat(test.approvals.list(BOB)).isEmpty();
            assertThat(test.approvals.documentWrites(APP, ALICE, APP_APPROVER)).isEmpty();
            assertCode(() -> test.approvals.documentWrites(APP, BOB, WRONG_APP), "APPROVAL_ROLE_REQUIRED");
            assertCode(() -> test.approvals.approve(test.publicId, test.node, decision(row, true), BOB),
                    "DOCUMENT_WRITE_REVIEW_ROUTE_REQUIRED");
            assertCode(() -> test.decide(ALICE, APP_APPROVER, decision(row, true)),
                    "DOCUMENT_WRITE_SELF_APPROVAL_DENIED");
            assertCode(() -> test.decide(BOB, WRONG_APP, decision(row, true)), "APPROVAL_ROLE_REQUIRED");
            var foreign = new Actor("tenant-b", BOB.principalId(), BOB.roles(), BOB.attributes());
            assertCode(() -> test.decide(foreign, APP_APPROVER, decision(row, true)),
                    "DOCUMENT_WRITE_APPROVAL_NOT_FOUND");
            var changed = decision(row, true).put("snapshotDigest", Digest.sha256("other-parameters"));
            assertCode(() -> test.decide(BOB, APP_APPROVER, changed), "APPROVAL_SNAPSHOT_CHANGED");

            test.tick();
            assertThat(test.skill.posts.get()).isEqualTo(1);
            var accepted = decision(row, true);
            assertThat(test.decide(BOB, APP_APPROVER, accepted)).containsEntry("status", "DECISION_RECORDED");
            assertThat(test.decide(BOB, APP_APPROVER, accepted)).containsEntry("deduped", true);
            assertCode(() -> test.decide(BOB, APP_APPROVER, accepted.deepCopy().put("approved", false)),
                    "DOCUMENT_WRITE_DECISION_EXISTS");
            assertThat(test.runStatus()).isEqualTo("WAITING_APPROVAL");
            assertThat(test.skill.outbound.get()).isZero();
            test.tick();
            test.tick();

            assertThat(test.runStatus()).isEqualTo("SUCCEEDED");
            assertThat(test.callValue("status")).isEqualTo("SUCCEEDED");
            assertThat(test.callValue("idempotency_key")).isEqualTo(originalIdempotency);
            assertThat(test.callAttempt()).isNotEqualTo(waitingAttempt);
            assertThat(test.f.db.queryForObject("select id from engine.tool_call where run_id=?", Long.class, test.run)).isEqualTo(call);
            assertThat(test.skill.posts.get()).isEqualTo(2);
            assertThat(test.skill.outbound.get()).isEqualTo(1);
            assertThat(test.f.db.queryForObject("""
                    select count(*) from engine.action_plan where call_id=? and status='EXECUTED'
                      and executed_status='SUCCEEDED' and execute_granted_at is not null
                      and business_key is not null and business_key<>execute_key
                    """, Long.class, call)).isEqualTo(1L);
            assertThat(test.f.db.queryForObject("select count(*) from engine.run_event where run_id=? and type='APPROVAL_DONE'",
                    Long.class, test.run)).isEqualTo(1L);
            assertThat(test.f.db.queryForObject("""
                    select count(*) from engine.material_scope m join engine.run_event e on e.id::text=m.material_id
                    where m.kind='run-event' and e.run_id=? and e.type in ('WAITING_APPROVAL','APPROVAL_DONE')
                    """, Long.class, test.run)).isEqualTo(2L);
        }
    }

    @Test
    void rejectionClosesRegisteredCallWithoutExternalRequest() throws Exception {
        try (var test = new Candidate(false, false)) {
            test.tick();
            test.decide(BOB, APP_APPROVER, decision(test.onlyPending(), false));
            test.tick();
            assertThat(test.runStatus()).isEqualTo("FAILED");
            assertThat(test.callValue("status")).isEqualTo("FAILED");
            assertThat(test.callValue("error_semantic")).isEqualTo("APPROVAL_REJECTED");
            assertThat(test.skill.posts.get()).isEqualTo(1);
            assertThat(test.skill.outbound.get()).isZero();
        }
    }

    @Test
    void expiredDecisionCannotResumeAndLegacySweeperLeavesProtectedMaterialsAlone() throws Exception {
        try (var test = new Candidate(false, true)) {
            test.tick();
            var row = test.onlyPending();
            Instant expires = Instant.parse(row.get("expiresAt").toString());
            Thread.sleep(Math.max(10, Duration.between(Instant.now(), expires).toMillis() + 80));
            test.approvals.expire();
            assertThat(test.runStatus()).isEqualTo("WAITING_APPROVAL");
            assertCode(() -> test.decide(BOB, APP_APPROVER, decision(row, true)), "APPROVAL_EXPIRED");
            test.tick();
            assertThat(test.runStatus()).isEqualTo("FAILED");
            assertThat(test.callValue("error_semantic")).isEqualTo("APPROVAL_TIMEOUT");
            assertThat(test.skill.outbound.get()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "doc_docx_write", "doc_xlsx_write" })
    void unknownAfterDispatchUsesOnlyReadOnlyReceiptAndNeverWritesAgain(String skillCode) throws Exception {
        try (var test = new Candidate(true, false, skillCode)) {
            test.tick();
            test.decide(BOB, APP_APPROVER, decision(test.onlyPending(), true));
            test.tick();
            test.tick();
            assertThat(test.skill.outbound.get()).isEqualTo(1);
            assertThat(test.skill.posts.get()).isEqualTo(2);
            assertThat(test.skill.reconciles.get()).isEqualTo(1);
            assertThat(test.skill.factReads.get()).isEqualTo(2);
            assertThat(test.runStatus()).isEqualTo("FAILED");
            assertThat(test.callValue("status")).isEqualTo("UNKNOWN");
            assertThat(test.f.db.queryForObject("select error->>'semantic' from engine.node_instance where id=?",
                    String.class, test.node)).isEqualTo("WRITE_OUTCOME_UNKNOWN");
        }
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable work, String code) {
        assertThatThrownBy(work).isInstanceOfSatisfying(PlatformException.class,
                failure -> assertThat(failure.code()).isEqualTo(code));
    }

    private static ObjectNode decision(Map<String, Object> row, boolean approved) {
        return Json.object().put("requestId", UUID.randomUUID().toString()).put("approved", approved)
                .put("snapshotDigest", row.get("snapshotDigest").toString());
    }

    private static final class Candidate implements AutoCloseable {
        final RunAuthorityFixture f;
        final RunScheduleRepository queue;
        final RunScheduler scheduler;
        final ApprovalService approvals;
        final SkillSide skill;
        final long run;
        final long node;
        final String publicId;

        Candidate(boolean unknown, boolean shortDeadline) throws Exception {
            this(unknown, shortDeadline, TOOL);
        }

        Candidate(boolean unknown, boolean shortDeadline, String skillCode) throws Exception {
            f = new RunAuthorityFixture("agent_platform_iam_docx_approval_v12");
            try {
                var trace = FlowMaterialScopePostgresTest.trace(f);
                f.db.execute("truncate engine.run restart identity cascade");
                f.iam.advanceClock(Duration.between(f.iam.clock().instant(),
                        Instant.now().minusSeconds(shortDeadline ? 267 : 0)));
                run = insert(f, trace, skillCode);
                node = f.db.queryForObject("select id from engine.node_instance where run_id=? and node_def_id='invoke'",
                        Long.class, run);
                publicId = f.db.queryForObject("select public_id from engine.run where id=?", String.class, run);
                approvals = new ApprovalService(trace);
                skill = new SkillSide(f, trace, unknown, skillCode);
                queue = new RunScheduleRepository(trace, true);
                scheduler = new RunScheduler(queue, 1, 1, 10, 90000, 1000);
                new RunService(trace, skill, new FlowDriver(trace, null), null, scheduler,
                        new RunAuthority(f.store, f.engine, f.iam.clock(), Duration.ofSeconds(3)));
            } catch (RuntimeException | Error failure) {
                f.close();
                throw failure;
            }
        }

        void tick() throws Exception {
            queue.wake(run);
            scheduler.poll();
            long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (scheduler.activeWorkers() > 0 && System.nanoTime() < until) Thread.sleep(10);
            assertThat(scheduler.activeWorkers()).isZero();
            assertThat(scheduler.available(Queue.INTERACTIVE)).isEqualTo(1);
        }

        String runStatus() {
            return f.db.queryForObject("select status from engine.run where id=?", String.class, run);
        }

        String callValue(String column) {
            if (!Set.of("status", "error_semantic", "idempotency_key").contains(column)) throw new AssertionError();
            return f.db.queryForObject("select " + column + " from engine.tool_call where run_id=?", String.class, run);
        }

        long callAttempt() {
            return f.db.queryForObject("select attempt_id from engine.tool_call where run_id=?", Long.class, run);
        }

        Map<String, Object> onlyPending() {
            var rows = approvals.documentWrites(APP, BOB, APP_APPROVER);
            assertThat(rows).hasSize(1);
            return rows.getFirst();
        }

        Map<String, Object> decide(Actor actor, Grant grant, JsonNode request) throws Exception {
            var resource = PortalRuntimeRoutes.documentWriteDecisionResource(APP, publicId, node);
            String action = "proxy.engine.post.ConfirmationCenterController.decideDocumentWrite";
            var call = new ServiceCall("engine", action, resource);
            f.iam.portalActor(actor);
            try (var gateway = f.iam.client("gateway")) {
                var ticket = gateway.exchange(f.iam.portal(), call);
                var method = new HandlerMethod(new ConfirmationCenterController(null),
                        ConfirmationCenterController.class.getMethod("decideDocumentWrite", String.class,
                                String.class, long.class, JsonNode.class));
                return authorized(f, ticket, "POST", "/admin/confirmation-center/document-writes/" + publicId + "/" + node,
                        "/admin/confirmation-center/document-writes/{runId}/{nodeId}", method,
                        () -> approvals.decideDocumentWrite(APP, publicId, node, request, grant, AuthorityContext.currentRetained()));
            } finally {
                f.iam.portalActor(ALICE);
            }
        }

        @Override public void close() {
            try { scheduler.close(); } finally { f.close(); }
        }
    }

    private static long insert(RunAuthorityFixture f, TraceStore trace, String skillCode) throws Exception {
        var publicSnapshot = (ObjectNode) f.snapshot();
        String sha = Digest.sha256("frozen-contract:" + skillCode);
        String target = "skill:" + skillCode + "@1#" + sha;
        publicSnapshot.set("config", Json.tree(Map.of("skillRefs",
                List.of(Map.of("code", skillCode, "version", 1, "usage", "PLAN", "enabled", true)))));
        publicSnapshot.set("dependencyVersions", Json.tree(Map.of("skillRefs",
                List.of(Map.of("code", skillCode, "version", 1, "usage", "PLAN", "enabled", true,
                        "sha256", sha, "skillVersionId", 30L)))));
        var snapshot = PlanSkill.project(publicSnapshot, target);
        String uuid = UUID.randomUUID().toString();
        String hash = Digest.sha256(uuid);
        return f.admitted(p -> f.tx.execute(tx -> {
            long run = f.store.createPublished(p, snapshot, Json.tree(Map.of("title", "synthetic document", "intentId", uuid)),
                    Json.tree(Map.of("appVer", 1)), f.budget(), "FULL", uuid, Set.of("config"));
            long task = f.db.queryForObject("""
                    insert into engine.task(public_id,tenant_id,principal_id,app_code,config_release_id,config_digest,
                      mode,purpose,goal,input_ref,input_digest,role,state,request_id,request_digest)
                    values(?,'tenant-a','alice','app-a','appver-12',?,'PLAN','EXECUTE','fixture','fixture',?,
                      'PLANNED_EXEC','RUNNING',?,?) returning id
                    """, Long.class, "task_" + uuid, RunAuthorityFixture.ROOT.versionDigest(), hash, uuid, hash);
            long plan = f.db.queryForObject("""
                    insert into engine.plan_revision(tenant_id,plan_id,revision,owner_task_id,schema_version,goal_spec,
                      validation_status,digest,created_by)
                    values('tenant-a',?,1,?,'v1','{}','VALID',?,'alice') returning id
                    """, Long.class, "plan_" + uuid, task, hash);
            f.db.update("update engine.task set selected_plan_revision_id=? where id=?", plan, task);
            f.db.update("""
                    insert into engine.plan_step(plan_revision_id,step_id,kind,target_ref,input_bindings)
                    values(?,'entry','SKILL',?,'{}')
                    """, plan, target);
            f.db.update("insert into engine.task_step(task_id,step_id,state,run_id) values(?,'entry','RUNNING',?)", task, run);
            f.db.update("""
                    insert into engine.task_dispatch(task_id,step_id,dispatch_key,state,available_at,run_id)
                    values(?,'entry',?,'DONE',now(),?)
                    """, task, hash, run);
            int seq = 0;
            for (var node : snapshot.path("definition").path("nodes")) {
                trace.createNode(run, node.path("id").asText(), ++seq, node.path("type").asText(), node, p);
            }
            return run;
        }));
    }

    private static <T> T authorized(RunAuthorityFixture f, ServiceTicket ticket, String httpMethod,
            String path, String template, HandlerMethod handler, Supplier<T> work) throws Exception {
        var request = new MockHttpServletRequest(httpMethod, path);
        request.addParameter("appCode", APP);
        var response = new MockHttpServletResponse();
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, template);
        var security = new ServiceAuthorization("engine", new ServiceRoutePolicy(), f.engine);
        try (var decoder = new TrustedJwtDecoder(f.iam.config("engine"), f.iam.clock(), true)) {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(decoder.decode(ticket.value()), List.of()));
            security.preHandle(request, response, handler);
            return work.get();
        } finally {
            security.afterCompletion(request, response, handler, null);
            SecurityContextHolder.clearContext();
            RequestContextHolder.resetRequestAttributes();
        }
    }

    /** Only the last hop is synthetic. Approval lookup and the exclusive claim are real Engine callbacks. */
    private static final class SkillSide extends RuntimeClients {
        final RunAuthorityFixture f;
        final ToolCalls toolCalls;
        final boolean unknown;
        final String skillCode;
        final AtomicInteger posts = new AtomicInteger(), outbound = new AtomicInteger(), factReads = new AtomicInteger();
        final AtomicInteger reconciles = new AtomicInteger(), beforeApprovalDenied = new AtomicInteger();
        volatile JsonNode receipt;
        private long firstRegistration = -1;

        SkillSide(RunAuthorityFixture f, TraceStore trace, boolean unknown, String skillCode) {
            this.f = f;
            this.toolCalls = new ToolCalls(trace);
            this.unknown = unknown;
            this.skillCode = skillCode;
        }

        @Override public JsonNode planSkill(RetainedAuthorization proof, String code, long callId, Object body) {
            assertThat(code).isEqualTo(skillCode);
            if (body == null) {
                factReads.incrementAndGet();
                if (receipt == null) throw new PlatformException(404, "FAKE_NO_FACT", "no external call");
                return receipt;
            }
            posts.incrementAndGet();
            JsonNode call = Json.tree(body);
            var registration = callback(proof, callId, "tool.authority.read", "get", null,
                    () -> toolCalls.get(callId, Actor.current()));
            long createdAt = ((Number) registration.get("documentInvocationCreatedAt")).longValue();
            if (firstRegistration == -1) firstRegistration = createdAt;
            assertThat(createdAt).isEqualTo(firstRegistration).isPositive();
            var lease = Json.object();
            lease.set("owner", call.path("leaseOwner"));
            lease.set("attemptId", call.path("attemptId"));
            var approval = callback(proof, callId, "tool.approval.read", "approval", null,
                    () -> toolCalls.approval(callId, Actor.current()));
            if (!Boolean.TRUE.equals(approval.get("approved"))) {
                assertCode(() -> callback(proof, callId, "tool.claim", "claim", lease,
                        () -> toolCalls.claim(callId, lease, Actor.current())), "APPROVAL_REQUIRED");
                beforeApprovalDenied.incrementAndGet();
                return Json.tree(Map.of("status", "WAITING_APPROVAL", "confirmation", Map.of(
                        "roles", List.of("APPROVER"), "callId", callId, "skillVersionId", call.path("skillVersionId"),
                        "args", call.path("arguments"), "parametersDigest", call.path("argsDigest"),
                        "skillContractSha256", call.path("skillContractSha256"), "approvalMode", "SINGLE_STEP",
                        "risk", "STANDARD", "businessIntentInput", "intentId")));
            }
            var issued = Json.tree(approval.get("actionPlan"));
            assertThat(issued.path("idempotencyKey").asText()).isNotBlank()
                    .isNotEqualTo(issued.path("executeKey").asText());
            lease.set("executeKey", issued.path("executeKey"));
            var claimed = callback(proof, callId, "tool.claim", "claim", lease,
                    () -> toolCalls.claim(callId, lease, Actor.current()));
            assertThat(claimed).containsEntry("claimed", true);
            outbound.incrementAndGet();
            String status = unknown ? "UNKNOWN" : "SUCCEEDED";
            var fact = (ObjectNode) lease.deepCopy();
            fact.put("status", status).set("result", Json.tree(Map.of("outputFileId", "fixture")));
            assertThat(callback(proof, callId, "tool.fact.record", "fact", fact,
                    () -> toolCalls.fact(callId, fact, Actor.current()))).containsEntry("accepted", true);
            var external = Json.object().put("callId", callId).put("status", status).put("isMock", false).put("callKind", "FORMAL");
            for (String field : List.of("runId", "attemptId", "nodeInstanceId", "skillVersionId", "skillContractSha256", "argsDigest"))
                external.set(field, call.get(field));
            external.put("factSha256", Digest.sha256(Json.canonical(external)));
            receipt = external;
            return receipt;
        }

        @Override public JsonNode reconcileDocumentSkill(RetainedAuthorization proof, String code, long callId) {
            assertThat(code).isEqualTo(skillCode);
            reconciles.incrementAndGet();
            return receipt;
        }

        private <T> T callback(RetainedAuthorization proof, long id, String action, String method, JsonNode body,
                Supplier<T> work) {
            var root = proof.current().call().resource();
            var execute = new ServiceCall("skill", "skill.execute", root);
            try (var client = f.iam.client("skill")) {
                var execution = client.authorizeRetained(f.engine.forward(proof.current(), execute).value(), execute);
                var ticket = client.forward(execution.current(), new ServiceCall("engine", action, root));
                var controller = new ToolCallController(toolCalls);
                var endpoint = body == null ? ToolCallController.class.getMethod(method, long.class)
                        : ToolCallController.class.getMethod(method, long.class, JsonNode.class);
                String suffix = method.equals("get") ? "" : "/" + method;
                return authorized(f, ticket, body == null ? "GET" : "POST", "/internal/tool-calls/" + id + suffix,
                        "/internal/tool-calls/{id}" + suffix, new HandlerMethod(controller, endpoint), work);
            } catch (RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }
    }
}
