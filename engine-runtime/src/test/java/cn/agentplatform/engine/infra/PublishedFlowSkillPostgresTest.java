package cn.agentplatform.engine.infra;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.*;
import cn.agentplatform.common.authority.HttpCurrentAuthorityClient.RetainedAuthorization;
import cn.agentplatform.engine.application.FlowDriver;
import cn.agentplatform.engine.domain.RunDispatch;
import com.fasterxml.jackson.databind.JsonNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** Real owned PG materials, leases and call registration. Retained IAM proofs are controlled fixtures. */
@EnabledIfEnvironmentVariable(named = "AGENT_R59_OWNED_DB",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:25459/agent_platform_r59_owned_test")
class PublishedFlowSkillPostgresTest {
    @Test
    void dispatchUsesExactNodePinAndCommittedParentOutputAndRejectsForeignOrAlteredCalls() {
        var source = new DriverManagerDataSource(System.getenv("AGENT_R59_OWNED_DB"), "agent_v12", "");
        Flyway.configure().dataSource(source).schemas("engine").defaultSchema("engine")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        var db = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var tx = new TransactionTemplate(manager);
        var trace = new TraceStore(db, manager);
        var authority = new RunAuthorityStore(source, Clock.systemUTC());
        var owner = new Actor("r59-" + UUID.randomUUID(), "dedicated-host", Set.of("AGENT_OPERATOR"), Map.of());
        var root = new ResourceBinding("app-version", "flow@2", "a".repeat(64));
        var grant = new DelegationRef("grant-flow-fixture", new SubjectKey(owner.tenantId(), owner.principalId()),
                Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.SECONDS));
        var admission = retained(owner, root, grant, "gateway", IntegrationTaskRoutes.CREATE, "INTEGRATION", "INTEGRATION");
        var local = retained(owner, root, grant, "engine", "run.advance", "DELEGATED", "INTEGRATION");
        var snapshot = Json.read("""
                {"appCode":"flow","versionNo":2,"versionId":44,"type":"FLOW",
                 "candidateSha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                 "config":{"flowRef":"flow"},"manifest":{"flowRef":"flow"},"definition":{"nodes":[
                  {"id":"start","type":"START"},
                  {"id":"lookup","type":"SKILL","args":{"region":"${start.output.region}"},
                   "skillRef":{"code":"bound_http","version":1}},
                  {"id":"end","type":"END","args":"${lookup.output}"}],
                  "edges":[{"from":"start","to":"lookup"},{"from":"lookup","to":"end"}]},
                 "dependencyVersions":{"skillRefs":[{"code":"bound_http","version":1,"skillVersionId":17,
                   "sha256":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","enabled":true}],"modelRefs":[]}}
                """);
        var budget = Json.tree(Map.of("limits", Map.of("maxSteps", 25, "modelCalls", 40, "totalTokens", 200000,
                "totalDurationMs", 600000, "maxDepth", 2), "consumed", Map.of("steps", 0, "modelCalls", 0, "tokens", 0, "depth", 0),
                "deadline", Instant.now().plusSeconds(300).toString()));
        long run;
        try (var ignored = bind(admission)) {
            run = tx.execute(status -> {
                long id = authority.createPublished(admission, snapshot, Json.tree(Map.of("region", "A")),
                        Json.tree(Map.of("appVer", 2)), budget, "FULL", null, Set.of());
                int seq = 0;
                for (var node : snapshot.at("/definition/nodes"))
                    trace.createNode(id, node.path("id").asText(), ++seq, node.path("type").asText(), node, admission);
                db.update("update engine.run set config_release_id='active-release',config_digest=? where id=?", "c".repeat(64), id);
                return id;
            });
        }
        db.update("update engine.run set dispatch_owner='runner',dispatch_generation=1,"
                + "dispatch_until=clock_timestamp()+interval '30 seconds' where id=?", run);
        assertTrue(authority.recordCheck(authority.load(run), local, null, Duration.ofSeconds(1)));
        var dispatch = new RunDispatch(run, "runner", 1, RunDispatch.Queue.INTERACTIVE);
        assertThrows(PlatformException.class, () -> trace.startOwnedFlow(dispatch, local));

        long task = db.queryForObject("""
                insert into engine.task(public_id,tenant_id,principal_id,app_code,config_release_id,config_digest,
                    mode,purpose,goal,input_ref,input_digest,state,request_id,request_digest)
                values(?,?,?,'flow','active-release',?,'AGENT','EXECUTE','lookup','local-fixture',?,'QUEUED',?,?) returning id
                """, Long.class, "task-" + UUID.randomUUID().toString().replace("-", "").substring(0,20), owner.tenantId(),
                owner.principalId(), "c".repeat(64), "d".repeat(64), "test-request", "1".repeat(64));
        db.update("insert into engine.task_integration_scope(task_id,credential_id,biz_system_code,data_labels) values(?,7,'biz-test','[]')", task);
        db.update("insert into engine.task_step(task_id,step_id,state,run_id) values(?,'entry','READY',?)", task, run);
        db.update("insert into engine.task_dispatch(task_id,step_id,dispatch_key,state,run_id,available_at)"
                + " values(?,'entry',?,'PENDING',?,now())", task, Digest.sha256("dispatch-" + run), run);

        var nodes = trace.startOwnedFlow(dispatch, local);
        var start = trace.prepareAndClaimFlow(nodes.get(0), "node-runner", dispatch, local);
        var output = new FlowDriver(trace, null).executeFlow(start, dispatch, local);
        assertTrue(trace.commitFlow(nodes.get(0), TraceStore.number(start.node(), "attemptId"),
                start.node().get("lease_owner").toString(), output, dispatch, local));
        var lookup = trace.prepareAndClaimFlow(nodes.get(1), "node-runner", dispatch, local);
        long attempt = TraceStore.number(lookup.node(), "attemptId");
        String lease = lookup.node().get("lease_owner").toString();
        assertThrows(PlatformException.class, () -> trace.registerIntegrationFlowSkill(dispatch, nodes.get(1), attempt, "wrong", local));
        var registered = trace.registerIntegrationFlowSkill(dispatch, nodes.get(1), attempt, lease, local);
        long callId = TraceStore.number(registered, "callId");
        assertEquals(17L, registered.get("skillVersionId"));
        assertEquals(Json.tree(Map.of("region", "A")), registered.get("arguments"));
        assertEquals(Digest.sha256(Json.canonical(registered.get("arguments"))), registered.get("argsDigest"));
        assertEquals(callId, TraceStore.number(trace.registerIntegrationFlowSkill(dispatch, nodes.get(1), attempt, lease, local), "callId"));

        var callback = retained(owner, root, grant, "skill", "tool.authority.read", "DELEGATED", "INTEGRATION");
        try (var ignored = bind(callback)) {
            tx.executeWithoutResult(status -> trace.lockSkillCallback(run, callId, owner));
            db.update("update engine.tool_call set args_digest=? where id=?", "e".repeat(64), callId);
            assertThrows(PlatformException.class, () -> tx.executeWithoutResult(status -> trace.lockSkillCallback(run, callId, owner)));
        }
    }

    private static RetainedAuthorization retained(Actor actor, ResourceBinding root, DelegationRef grant, String caller, String action,
            String source, String origin) {
        Instant now = Instant.now();
        var op = new OperationBinding("integration-test-op", source, origin, now, now.plusSeconds(50), grant.value(),
                new SubjectKey(actor.tenantId(), actor.principalId()), root, MaterialAuthorization.ceilingSha256(actor));
        var current = new VerifiedAuthority(actor, caller, new ServiceCall("engine", action, root), grant, "1",
                now, now.plusSeconds(45), "decision-" + action, op);
        var proof = mock(RetainedAuthorization.class);
        when(proof.current()).thenReturn(current);
        when(proof.hasInitialProof()).thenReturn(true);
        when(proof.requireInitialCeiling()).thenReturn(actor);
        when(proof.requireOriginAuthenticationId()).thenReturn("origin-flow-fixture");
        return proof;
    }

    private static AuthorityContext bind(RetainedAuthorization proof) {
        return ReflectionTestUtils.invokeMethod(AuthorityContext.class, "bindRetained", proof,
                (Supplier<RetainedAuthorization>) () -> proof);
    }
}
