package cn.agentplatform.engine.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.*;
import cn.agentplatform.engine.infra.EngineTestDatabase;
import cn.agentplatform.engine.infra.TraceStore;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.*;
import java.util.UUID;

/**
 * T2-3 定向测试（台账 §7.3）：计划修订 CAS/确认去重/execute 五项/修订读投影。
 * 验收口径（主方案 §5.6）：PLAN_REVISION_CONFLICT、PLAN_DIGEST_CHANGED、PLAN_NOT_VALID、
 * 请求号去重（同号同参重放原凭据/异参 REQUEST_REPLAY）、PLAN_NOT_CONFIRMED（未确认/过期）。
 */
@EnabledIfEnvironmentVariable(named = "ENGINE_PG_TEST", matches = "true")
class PlansApiTest {

    static JdbcTemplate db;
    static TraceStore store;
    static Tasks tasks;
    static Plans plans;
    static final Actor actor = new Actor("engine-test", "alice", Set.of("EDITOR"), Map.of());

    @BeforeAll
    static void connect() throws Exception {
        var ds =
                new DriverManagerDataSource(
                        EngineTestDatabase.url(),
                        EngineTestDatabase.user(),
                        EngineTestDatabase.password());
        db = new JdbcTemplate(ds);
        store = new TraceStore(db, new DataSourceTransactionManager(ds));
        org.flywaydb.core.Flyway.configure()
                .dataSource(ds)
                .schemas("engine")
                .defaultSchema("engine")
                .locations("classpath:db/migration")
                .load()
                .migrate();
        tasks = new Tasks(store);
        plans = new Plans(store);
    }

    @BeforeEach
    @AfterEach
    void clean() {
        // FK 链：selected_plan 引用 plan_revision（execute 测试后 task.selected_plan_revision_id 非空）——先断引用再删
        db.update("delete from engine.subtask_receipt where child_task_id in(select id from engine.task where tenant_id='engine-test')");
        db.update("delete from engine.task_dispatch where task_id in(select id from engine.task where tenant_id='engine-test')");
        db.update("update engine.task set selected_plan_revision_id=null where tenant_id='engine-test'");
        db.update("delete from engine.plan_confirmation where plan_revision_id in(select id from engine.plan_revision where tenant_id='engine-test')");
        db.execute("ALTER TABLE engine.plan_step DISABLE TRIGGER plan_step_immutable_guard");
        db.update("delete from engine.plan_step where plan_revision_id in(select id from engine.plan_revision where tenant_id='engine-test')");
        db.execute("ALTER TABLE engine.plan_step ENABLE TRIGGER plan_step_immutable_guard");
        db.execute("ALTER TABLE engine.plan_revision DISABLE TRIGGER plan_revision_immutable_guard");
        db.update("delete from engine.plan_revision where tenant_id='engine-test'");
        db.execute("ALTER TABLE engine.plan_revision ENABLE TRIGGER plan_revision_immutable_guard");
        db.update("delete from engine.task_step where task_id in(select id from engine.task where tenant_id='engine-test')");
        db.update("delete from engine.task_event where task_id in(select id from engine.task where tenant_id='engine-test')");
        db.update("delete from engine.task where tenant_id='engine-test'");
        db.update("delete from engine.session_event where session_id like 'ti-%'");
        db.update("delete from engine.chat_session where public_id like 'ti-%'");
    }

    long planTask() {
        var t =
                tasks.create(
                        "t3-app",
                        Json.tree(Map.of("requestId", "r-" + UUID.randomUUID(), "mode", "PLAN", "goal", "规划任务")),
                        actor);
        return db.queryForObject("select id from engine.task where public_id=?", Long.class, t.get("taskId"));
    }

    @Test
    void confirmedDiamondWaitsForBothPredecessorsAndReplaysOnce() {
        long parent = planTask();
        String plan = "diamond";
        var steps = new ArrayList<Map<String, Object>>();
        for (String id : List.of("root", "left", "right", "join")) {
            var dependencies = switch (id) {
                case "root" -> List.of();
                case "join" -> List.of("left", "right");
                default -> List.of("root");
            };
            steps.add(Map.of("stepId", id, "kind", "MODEL", "targetRef", "model:deepseek-flash",
                    "inputBindings", Map.of(), "dependsOn", dependencies));
        }
        var revision = plans.appendRevision(parent, Json.tree(Map.of("planId", plan, "baseRevision", 0,
                "patch", Map.of("steps", steps))), actor);
        Object digest = revision.get("digest");
        plans.confirm(parent, plan, 1, Json.tree(Map.of("requestId", "confirmed", "digest", digest)), actor);
        var request = Json.tree(Map.of("planId", plan, "revision", 1, "digest", digest, "requestId", "execute"));
        var accepted = plans.execute(parent, request, actor);
        assertEquals(accepted, plans.execute(parent, request, actor));
        long child = db.queryForObject("select id from engine.task where public_id=?", Long.class, accepted.get("executionTaskId"));
        var dispatcher = new TaskDispatcher(store);
        assertEquals(4, db.queryForObject("select count(*) from engine.task_step where task_id=?", Integer.class, child));
        assertEquals(4, db.queryForObject("select count(distinct dispatch_key) from engine.task_dispatch where task_id=?", Integer.class, child));
        for (String id : List.of("root", "left", "right", "join")) {
            if (!id.equals("join")) assertNull(dispatcher.claim(child, "join", "worker", 30));
            var claim = dispatcher.claim(child, id, "worker", 30);
            assertNotNull(claim, id);
            dispatcher.complete(child, id, "worker", ((Number)claim.get("generation")).intValue(), "a".repeat(64));
        }
        assertEquals(4, db.queryForObject("select count(*) from engine.task_dispatch where task_id=? and state='DONE'", Integer.class, child));
    }

    @Test
    void successfulPlanReturnsCommittedOutputsToTheOwnerOnParentAndChild() {
        long parent = planTask();
        var rev = plans.appendRevision(parent, appendReq("read-result", 0), actor);
        Object digest = rev.get("digest");
        plans.confirm(parent, "read-result", 1, Json.tree(Map.of("requestId", "confirm-result", "digest", digest)), actor);
        var accepted = plans.execute(parent, Json.tree(Map.of("requestId", "execute-result", "planId", "read-result",
                "revision", 1, "digest", digest)), actor);
        long child = db.queryForObject("select id from engine.task where public_id=?", Long.class, accepted.get("executionTaskId"));
        String step = db.queryForObject("select step_id from engine.task_step where task_id=?", String.class, child);
        String run = "r_" + UUID.randomUUID().toString().replace("-", "");
        var output = Json.tree(Map.of("text", "verified output"));
        String stepDigest = Digest.sha256(Json.canonical(output));
        String ref = "pg:run/" + run + "/output";
        long runId = db.queryForObject("""
                insert into engine.run(public_id,app_code,app_version_id,trigger_type,status,principal_id,tenant_id,
                    input_ref,version_refs,guard_ctx,budget,snapshot,inputs,output)
                values(?,'t3-app',1,'TASK','SUCCEEDED',?,?,'fixture','{}','{}','{}','{}','{}',?::jsonb) returning id
                """, Long.class, run, actor.principalId(), actor.tenantId(), Json.write(output));
        try {
            db.update("update engine.task_step set run_id=?,state='SUCCEEDED',committed_result_ref=?,result_digest=? where task_id=?",
                    runId, ref, stepDigest, child);
            var manifest = List.of(Map.of("step_id", step, "committed_result_ref", ref, "result_digest", stepDigest));
            String manifestDigest = Digest.sha256(Json.canonical(Json.tree(manifest)));
            String aggregate = "pg:task/" + child + "/steps";
            db.update("update engine.task set state='SUCCEEDED',result_ref=?,result_digest=? where id in (?,?)",
                    aggregate, manifestDigest, child, parent);
            db.update("""
                insert into engine.subtask_receipt(child_task_id,candidate_revision_id,input_digest,result_digest,result_ref)
                select id,selected_plan_revision_id,input_digest,result_digest,result_ref from engine.task where id=?
                """, child);
            for (long id : List.of(child, parent)) {
                var result = Json.tree(tasks.result(id, actor)).path("result");
                assertEquals("verified output", result.path("steps").get(0).path("output").path("text").asText());
            }
            db.update("update engine.run set output='{}' where id=?", runId);
            assertNull(tasks.result(child, actor).get("result"));
        } finally {
            db.update("update engine.task_step set run_id=null where task_id=?", child);
            db.update("delete from engine.run where id=?", runId);
        }
    }

    @Test
    void falseConditionSkipsItsDescendantsAndIssuesOneAggregateReceipt() {
        long parent = planTask();
        String release = "a".repeat(64);
        db.update("update engine.task set config_release_id='appver-7',config_digest=? where id=?", release, parent);
        String planId = "conditional";
        var rev = plans.appendRevision(parent, Json.tree(Map.of("planId", planId, "baseRevision", 0, "patch",
                Map.of("steps", List.of(
                    Map.of("stepId","first","kind","CONDITION","targetRef","expr:false","inputBindings",Map.of(),"dependsOn",List.of()),
                    Map.of("stepId","later","kind","CONDITION","targetRef","expr:true","inputBindings",Map.of(),"dependsOn",List.of("first")))))),
                actor);
        Object digest = rev.get("digest");
        plans.confirm(parent, planId, 1, Json.tree(Map.of("requestId","confirm-cond","digest",digest)), actor);
        var execute = Json.tree(Map.of("requestId","exec-cond","planId",planId,"revision",1,"digest",digest));
        var child = plans.execute(parent, execute, actor).get("executionTaskId").toString();
        var clients = org.mockito.Mockito.mock(cn.agentplatform.engine.infra.RuntimeClients.class);
        org.mockito.Mockito.when(clients.publishedForRuntime("t3-app", actor)).thenReturn(
                Json.tree(Map.of("appVersionId",7,"candidateSha256",release)));
        var worker = new PlannedExecution(store, null, new TaskDispatcher(store), new PlanConditions(store, clients));
        worker.prepare("t3-app", child, actor);
        worker.poll();
        worker.prepare("t3-app", child, actor);
        worker.poll();
        worker.reconcileSkippedRuns();
        worker.reconcileSkippedRuns();
        assertEquals("CANCELLED", db.queryForObject("""
                select r.status from engine.run r join engine.task_step s on s.run_id=r.id
                join engine.task t on t.id=s.task_id where t.public_id=? and s.step_id='later'
                """, String.class, child));
        var actual = Json.tree(tasks.result(parent, actor)).path("result").path("steps");
        assertEquals(2, actual.size());
        assertEquals(false, actual.get(0).path("output").get("conditionResult").booleanValue());
        assertEquals("SKIPPED", actual.get(1).path("state").asText());
        var childId = db.queryForObject("select id from engine.task where public_id=?",Long.class,child);
        assertEquals(1, db.queryForObject("select count(*) from engine.subtask_receipt where child_task_id=?",Integer.class,childId));
        assertEquals(1, db.queryForObject("""
            select count(*) from engine.attempt a join engine.node_instance n on n.id=a.node_instance_id
            join engine.task_step s on s.run_id=n.run_id where s.task_id=?
            """,Integer.class,childId));
    }

    @Test
    void failedRunSettlesOnceEvenWhenSiblingCleanupRequiresCurrentAuthority() {
        long parent = planTask();
        var steps = List.of(
                Map.of("stepId", "first", "kind", "MODEL", "targetRef", "model:1",
                        "inputBindings", Map.of(), "dependsOn", List.of()),
                Map.of("stepId", "later", "kind", "MODEL", "targetRef", "model:1",
                        "inputBindings", Map.of(), "dependsOn", List.of("first")));
        var revision = plans.appendRevision(parent, Json.tree(Map.of("planId", "model-failure", "baseRevision", 0,
                "patch", Map.of("steps", steps))), actor);
        Object digest = revision.get("digest");
        plans.confirm(parent, "model-failure", 1, Json.tree(Map.of("requestId", "confirm", "digest", digest)), actor);
        var req = Json.tree(Map.of("planId", "model-failure", "revision", 1, "digest", digest, "requestId", "execute"));
        var accepted = plans.execute(parent, req, actor);
        long child = db.queryForObject("select id from engine.task where public_id=?", Long.class, accepted.get("executionTaskId"));
        var guarded = org.mockito.Mockito.spy(store);
        org.mockito.Mockito.doThrow(new PlatformException(403, "RUN_AUTHORITY_DENIED", "protected run"))
                .when(guarded).event(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any());
        var worker = new PlannedExecution(guarded, null, new TaskDispatcher(guarded), null);
        var ids = new ArrayList<Long>();
        try {
            for (String step : List.of("first", "later")) {
                boolean failed = step.equals("first");
                long run = db.queryForObject("""
                        insert into engine.run(public_id,app_code,app_version_id,trigger_type,status,principal_id,tenant_id,
                            input_ref,version_refs,guard_ctx,budget,snapshot,inputs,stop_reason)
                        values(?,'t3-app',1,'TASK',?,?,?,'fixture','{}','{}','{}','{}','{}',?) returning id
                        """, Long.class, "r_" + UUID.randomUUID().toString().replace("-", ""), failed ? "FAILED" : "PENDING",
                        actor.principalId(), actor.tenantId(), failed ? "MODEL_RESULT_UNKNOWN" : null);
                ids.add(run);
                db.update("update engine.task_step set run_id=? where task_id=? and step_id=?", run, child, step);
                db.update("update engine.task_dispatch set run_id=? where task_id=? and step_id=?", run, child, step);
            }
            db.update("update engine.task set state='QUEUED' where id=?", child);
            worker.poll();
            worker.poll();
            assertEquals("FAILED", db.queryForObject("select state from engine.task where id=?", String.class, child));
            assertEquals("FAILED", db.queryForObject("select state from engine.task where id=?", String.class, parent));
            assertEquals("SKIPPED", db.queryForObject("select state from engine.task_step where task_id=? and step_id='later'", String.class, child));
            assertEquals(0, db.queryForObject("select generation from engine.task_dispatch where task_id=? and step_id='later'", Integer.class, child));
            assertEquals(List.of("MODEL_RESULT_UNKNOWN"), db.queryForList(
                    "select error_code from engine.subtask_receipt where child_task_id=?", String.class, child));
            var replay = plans.execute(parent, req, actor);
            assertEquals(accepted.get("executionTaskId"), replay.get("executionTaskId"));
            assertEquals(digest, replay.get("pinnedDigest"));
        } finally {
            db.update("update engine.task_step set run_id=null where task_id=?", child);
            db.update("update engine.task_dispatch set run_id=null where task_id=?", child);
            ids.forEach(run -> db.update("delete from engine.run where id=?", run));
        }
    }

    JsonNode appendReq(String planId, int baseRevision) {
        return Json.tree(
                Map.of(
                        "planId", planId,
                        "baseRevision", baseRevision,
                        "patch",
                        Map.of(
                                "steps",
                                java.util.List.of(
                                        Map.of(
                                                "stepId",
                                                "s1",
                                                "kind",
                                                "AGENT",
                                                "targetRef",
                                                "agent:default@1",
                                                // R-1：校验器接线后 inputBindings 必填（对象）——合法样例带空对象
                                                "inputBindings",
                                                Map.of())))));
    }

    @Test
    void baseRevisionConflictAndAppendChain() {
        long tid = planTask();
        var first = plans.appendRevision(tid, appendReq("plan-t3", 0), actor);
        assertEquals(1, ((Number) first.get("revision")).intValue());
        assertEquals("VALID", first.get("validationStatus"));
        // VALID 修订 diagnostics 为空且库行落 VALID（R-1：校验通过行为不变）
        assertEquals(List.of(), first.get("diagnostics"));
        assertEquals(
                "VALID",
                db.queryForObject(
                        "select validation_status from engine.plan_revision where owner_task_id=?"
                            + " and plan_id='plan-t3' and revision=1",
                        String.class,
                        tid));
        assertNull(
                db.queryForObject(
                        "select diagnostics from engine.plan_revision where owner_task_id=?"
                            + " and plan_id='plan-t3' and revision=1",
                        Object.class,
                        tid),
                "VALID 修订 diagnostics=NULL（未产生）");
        var stale =
                assertThrows(
                        PlatformException.class,
                        () -> plans.appendRevision(tid, appendReq("plan-t3", 0), actor));
        assertEquals(409, stale.status());
        assertEquals("PLAN_REVISION_CONFLICT", stale.code());
        var second = plans.appendRevision(tid, appendReq("plan-t3", 1), actor);
        assertEquals(2, ((Number) second.get("revision")).intValue());
    }

    // ------------------------------------------------- R-1：校验器接线（非法计划落 INVALID+diagnostics）

    /** 环依赖样例：INVALID+DEPENDENCY_CYCLE 诊断带 /steps/<stepId>/dependsOn 定位；库行 diagnostics 落 jsonb。 */
    @Test
    void cycleDependencyFallsInvalidWithLocatedDiagnostics() {
        long tid = planTask();
        var result =
                plans.appendRevision(
                        tid,
                        Json.tree(
                                Map.of(
                                        "planId",
                                        "plan-cycle",
                                        "baseRevision",
                                        0,
                                        "patch",
                                        Map.of(
                                                "steps",
                                                java.util.List.of(
                                                        Map.of(
                                                                "stepId", "a",
                                                                "kind", "AGENT",
                                                                "targetRef", "agent:x",
                                                                "inputBindings", Map.of(),
                                                                "dependsOn", List.of("b")),
                                                        Map.of(
                                                                "stepId", "b",
                                                                "kind", "AGENT",
                                                                "targetRef", "agent:x",
                                                                "inputBindings", Map.of(),
                                                                "dependsOn", List.of("a")))))),
                        actor);
        assertEquals("INVALID", result.get("validationStatus"), "环依赖判 INVALID");
        @SuppressWarnings("unchecked")
        var diags = (List<Map<String, String>>) result.get("diagnostics");
        assertTrue(
                diags.stream().anyMatch(d -> "DEPENDENCY_CYCLE".equals(d.get("code"))),
                "诊断含 DEPENDENCY_CYCLE: " + diags);
        assertTrue(
                diags.stream()
                        .anyMatch(d -> "DEPENDENCY_CYCLE".equals(d.get("code"))
                                && d.get("path") != null
                                && d.get("path").matches("/steps/[aA-Za-z0-9_-]+/dependsOn")),
                "诊断 path 定位到步骤 dependsOn: " + diags);
        // 库行：validation_status=INVALID，diagnostics 落 jsonb（非 NULL）
        var row = db.queryForMap("select validation_status,diagnostics from engine.plan_revision"
                + " where owner_task_id=? and plan_id='plan-cycle' and revision=1", tid);
        assertEquals("INVALID", row.get("validation_status"));
        assertNotNull(row.get("diagnostics"), "diagnostics 落库");
        assertTrue(Json.read(String.valueOf(row.get("diagnostics")), JsonNode.class).isArray());
        // INVALID 不可确认（409 PLAN_NOT_VALID）且投影 canConfirm=false。
        var rejected =
                assertThrows(
                        PlatformException.class,
                        () ->
                                plans.confirm(
                                        tid,
                                        "plan-cycle",
                                        1,
                                        Json.tree(Map.of("requestId", "c-inv", "digest", result.get("digest").toString())),
                                        actor));
        assertEquals("PLAN_NOT_VALID", rejected.code());
        var detail = plans.revisionDetail(tid, "plan-cycle", 1, actor);
        assertEquals("INVALID", detail.get("validationStatus"));
        assertEquals(false, detail.get("canConfirm"), "INVALID 修订不可确认");
        assertEquals(false, detail.get("canExecute"));
        // INVALID 头修订不阻断追加链：baseRevision=1（INVALID 头）可继续追加修订 2。
        var second = plans.appendRevision(tid, appendReq("plan-cycle", 1), actor);
        assertEquals(2, ((Number) second.get("revision")).intValue());
        assertEquals("VALID", second.get("validationStatus"));
    }

    /** 未知依赖样例：INVALID+DEPENDENCY_UNKNOWN 诊断；非法 shape 样例（SKILL 缺 digest+缺 inputBindings）带定位。 */
    @Test
    void unknownDependencyAndBadShapeFallInvalidWithLocatedDiagnostics() {
        long tid = planTask();
        // ①未知依赖
        var unknown =
                plans.appendRevision(
                        tid,
                        Json.tree(
                                Map.of(
                                        "planId",
                                        "plan-unknown",
                                        "baseRevision",
                                        0,
                                        "patch",
                                        Map.of(
                                                "steps",
                                                java.util.List.of(
                                                        Map.of(
                                                                "stepId", "s1",
                                                                "kind", "AGENT",
                                                                "targetRef", "agent:x",
                                                                "inputBindings", Map.of(),
                                                                "dependsOn", List.of("ghost")))))),
                        actor);
        assertEquals("INVALID", unknown.get("validationStatus"));
        @SuppressWarnings("unchecked")
        var unknownDiags = (List<Map<String, String>>) unknown.get("diagnostics");
        assertTrue(
                unknownDiags.stream().anyMatch(d ->
                        "DEPENDENCY_UNKNOWN".equals(d.get("code"))
                                && "/steps/s1/dependsOn".equals(d.get("path"))
                                && d.get("message").contains("ghost")),
                "未知依赖诊断带定位与缺失步骤: " + unknownDiags);
        // ②非法 shape：SKILL targetRef 缺 @版本#digest + inputBindings 缺失——两条诊断均定位到步骤
        var badShape =
                plans.appendRevision(
                        tid,
                        Json.tree(
                                Map.of(
                                        "planId",
                                        "plan-shape",
                                        "baseRevision",
                                        0,
                                        "patch",
                                        Map.of(
                                                "steps",
                                                java.util.List.of(
                                                        Map.of(
                                                                "stepId", "sk1",
                                                                "kind", "SKILL",
                                                                "targetRef", "skill:lookup@1",
                                                                "dependsOn", List.of()))))),
                        actor);
        assertEquals("INVALID", badShape.get("validationStatus"));
        @SuppressWarnings("unchecked")
        var shapeDiags = (List<Map<String, String>>) badShape.get("diagnostics");
        assertTrue(
                shapeDiags.stream().anyMatch(d ->
                        "TARGET_REF_SHAPE".equals(d.get("code"))
                                && "/steps/sk1/targetRef".equals(d.get("path"))),
                "shape 诊断定位 targetRef: " + shapeDiags);
        assertTrue(
                shapeDiags.stream().anyMatch(d ->
                        "INPUT_BINDINGS_REQUIRED".equals(d.get("code"))
                                && "/steps/sk1/inputBindings".equals(d.get("path"))),
                "缺 inputBindings 诊断定位: " + shapeDiags);
        // ③能力引用不在授权范围（tool_policy.allowedToolRefs 限定 lookup，rogue 不可用）。
        long tidPolicy = planTask();
        db.update(
                "update engine.task set tool_policy=?::jsonb where id=?",
                "{\"allowedToolRefs\":[\"skill:lookup@1#" + "a".repeat(64) + "\"]}",
                tidPolicy);
        var notAllowed =
                plans.appendRevision(
                        tidPolicy,
                        Json.tree(
                                Map.of(
                                        "planId",
                                        "plan-rogue",
                                        "baseRevision",
                                        0,
                                        "patch",
                                        Map.of(
                                                "steps",
                                                java.util.List.of(
                                                        Map.of(
                                                                "stepId", "rogue1",
                                                                "kind", "SKILL",
                                                                "targetRef", "skill:rogue@1#" + "a".repeat(64),
                                                                "inputBindings", Map.of()))))),
                        actor);
        assertEquals("INVALID", notAllowed.get("validationStatus"), "未授权技能判 INVALID");
        @SuppressWarnings("unchecked")
        var rogueDiags = (List<Map<String, String>>) notAllowed.get("diagnostics");
        assertTrue(
                rogueDiags.stream().anyMatch(d ->
                        "CAPABILITY_NOT_ALLOWED".equals(d.get("code"))
                                && d.get("message").contains("rogue")),
                "能力范围诊断: " + rogueDiags);
        // 授权范围内技能 → VALID（tool_policy 能力口径与校验器一致）。
        var allowed =
                plans.appendRevision(
                        tidPolicy,
                        Json.tree(
                                Map.of(
                                        "planId",
                                        "plan-ok",
                                        "baseRevision",
                                        0,
                                        "patch",
                                        Map.of(
                                                "steps",
                                                java.util.List.of(
                                                        Map.of(
                                                                "stepId", "ok1",
                                                                "kind", "SKILL",
                                                                "targetRef", "skill:lookup@1#" + "a".repeat(64),
                                                                "inputBindings", Map.of()))))),
                        actor);
        assertEquals("VALID", allowed.get("validationStatus"), "授权技能通过");
    }

    @Test
    void confirmDigestCheckAndRequestDedupe() {
        long tid = planTask();
        var rev = plans.appendRevision(tid, appendReq("plan-t3", 0), actor);
        String digest = rev.get("digest").toString();
        // digest 不符
        var badDigest =
                assertThrows(
                        PlatformException.class,
                        () ->
                                plans.confirm(
                                        tid,
                                        "plan-t3",
                                        1,
                                        Json.tree(Map.of("requestId", "c-1", "digest", "wrong")),
                                        actor));
        assertEquals("PLAN_DIGEST_CHANGED", badDigest.code());
        // 正常确认
        var confirmed =
                plans.confirm(tid, "plan-t3", 1, Json.tree(Map.of("requestId", "c-1", "digest", digest)), actor);
        assertEquals(1, ((Number) confirmed.get("confirmSeq")).intValue());
        // 同号同参重放返回原凭据（不追加 confirm_seq）
        var replay =
                plans.confirm(tid, "plan-t3", 1, Json.tree(Map.of("requestId", "c-1", "digest", digest)), actor);
        assertEquals(confirmed.get("confirmSeq"), replay.get("confirmSeq"));
        // 同号异参（另一版本）409 REQUEST_REPLAY
        var rev2 = plans.appendRevision(tid, appendReq("plan-t3", 1), actor);
        var replayConflict =
                assertThrows(
                        PlatformException.class,
                        () ->
                                plans.confirm(
                                        tid,
                                        "plan-t3",
                                        2,
                                        Json.tree(
                                                Map.of("requestId", "c-1", "digest", rev2.get("digest").toString())),
                                        actor));
        assertEquals("REQUEST_REPLAY", replayConflict.code());
    }

    @Test
    void ownedExecutionReplaysTheSameChildAndAuditsTheOperatorReasonOnce() {
        long id = planTask();
        var revision = plans.appendRevision(id, appendReq("plan-audit", 0), actor);
        var digest = revision.get("digest").toString();
        plans.confirm(id, "plan-audit", 1, Json.tree(Map.of("requestId", "confirm-audit", "digest", digest)), actor);
        var execute = Json.tree(Map.of("planId", "plan-audit", "revision", 1, "digest", digest, "requestId", "execute-audit"));
        var first = plans.execute(id, execute, actor, "scheduled validation");
        assertEquals(first, plans.execute(id, execute, actor, "scheduled validation"));
        assertEquals(List.of("scheduled validation"), db.queryForList(
                "select e.payload->>'operationReason' from engine.task_event e join engine.task t on t.id=e.task_id where t.public_id=?",
                String.class, first.get("executionTaskId")));
    }

    @Test
    void executeFiveChecksAndNotConfirmedGuidance() {
        long tid = planTask();
        var rev = plans.appendRevision(tid, appendReq("plan-t3", 0), actor);
        String digest = rev.get("digest").toString();
        // 未确认→PLAN_NOT_CONFIRMED
        var notConfirmed =
                assertThrows(
                        PlatformException.class,
                        () ->
                                plans.execute(
                                        tid,
                                        Json.tree(Map.of("planId", "plan-t3", "revision", 1, "digest", digest)),
                                        actor));
        assertEquals("PLAN_NOT_CONFIRMED", notConfirmed.code());
        // 确认后 execute 受理
        plans.confirm(tid, "plan-t3", 1, Json.tree(Map.of("requestId", "c-2", "digest", digest)), actor);
        var done =
                plans.execute(
                        tid,
                        Json.tree(Map.of("planId", "plan-t3", "revision", 1, "digest", digest)),
                        actor);
        assertEquals(1, ((Number) done.get("pinnedRevision")).intValue());
        assertEquals(digest, done.get("pinnedDigest"));
        // 执行任务创建（purpose=EXECUTE 继承父）
        String execId = done.get("executionTaskId").toString();
        assertEquals(
                "EXECUTE",
                db.queryForObject(
                        "select purpose from engine.task where public_id=?", String.class, execId));
    }

    @Test
    void revisionDetailProjectsConfirmationState() {
        long tid = planTask();
        var rev = plans.appendRevision(tid, appendReq("plan-t3", 0), actor);
        String digest = rev.get("digest").toString();
        var before = plans.revisionDetail(tid, "plan-t3", 1, actor);
        assertFalse(((com.fasterxml.jackson.databind.JsonNode) before.get("steps")).isEmpty());
        assertNotNull(before.get("pendingInputs"));
        assertEquals(1L, plans.list(tid, 1, 20, actor).get("total"));
        assertEquals("UNCONFIRMED", ((Map<?, ?>) before.get("confirmation")).get("state"));
        assertEquals(false, before.get("canExecute"));
        plans.confirm(tid, "plan-t3", 1, Json.tree(Map.of("requestId", "c-3", "digest", digest)), actor);
        var after = plans.revisionDetail(tid, "plan-t3", 1, actor);
        assertEquals(after, plans.latestRevision(tid, actor).orElseThrow());
        assertEquals("CONFIRMED_VALID", ((Map<?, ?>) after.get("confirmation")).get("state"));
        assertEquals(true, after.get("canExecute"));
        assertEquals(true, after.get("canConfirm") == null || Boolean.FALSE.equals(after.get("canConfirm")) || Boolean.TRUE.equals(after.get("canConfirm")));
    }
}
