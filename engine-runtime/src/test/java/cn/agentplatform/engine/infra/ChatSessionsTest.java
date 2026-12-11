package cn.agentplatform.engine.infra;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.*;
import cn.agentplatform.engine.application.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.*;

@EnabledIfEnvironmentVariable(named = "ENGINE_PG_TEST", matches = "true")
class ChatSessionsTest {
    final TracePostgresTest fixture = new TracePostgresTest();

    @BeforeAll
    static void connect() throws Exception {
        TracePostgresTest.connect();
    }

    @BeforeEach
    void clean() {
        // H1-2 起 chat 轮次同事务写 session_event（FK→chat_session）——先清事件（触发器临时禁用）再清会话。
        TracePostgresTest.db.execute(
                "ALTER TABLE engine.session_event DISABLE TRIGGER session_event_append_only_guard");
        TracePostgresTest.db.update("delete from engine.session_event");
        TracePostgresTest.db.execute(
                "ALTER TABLE engine.session_event ENABLE TRIGGER session_event_append_only_guard");
        TracePostgresTest.db.update("delete from engine.chat_turn");
        TracePostgresTest.db.update("delete from engine.chat_session");
        fixture.clean();
    }

    @Test
    void deniedTurnsLeaveNoReservationOrMessageWhenSessionOwnerLosesAccess() {
        var snapshot = Json.read("""
                {"type":"CHAT","versionNo":1,"config":{"guard":{
                  "roles":["UM_ADMIN"],"attributes":{"region":["LOCAL"]}}}}
                """);
        var online = new java.util.concurrent.atomic.AtomicReference<>(snapshot);
        var clients = new RuntimeClients() {
            @Override
            public JsonNode publishedForRuntime(String code, Actor actor) {
                return online.get();
            }
        };
        var agent = new AgentDriver(TracePostgresTest.store, clients, new ContextAssembler());
        var runs = SchedulerTestResources.runs(TracePostgresTest.store, clients,
                new FlowDriver(TracePostgresTest.store, agent), agent);
        var sessions = new ChatSessions(TracePostgresTest.store, clients, runs);
        var region = Map.of("region", Set.of("LOCAL"));
        var owner = new Actor("engine-test", "alice", Set.of("UM_ADMIN"), region);
        String id = sessions.create("chat", owner).get("sessionId").toString();
        var request = Json.read("""
                {"requestId":"denied","inputs":{"message":"approve test order"}}
                """);
        var user = new Actor("engine-test", "alice", Set.of("USER"), region);
        var outside = new Actor("engine-test", "alice", owner.roles(), Map.of());
        for (var actor : List.of(user, outside)) {
            var error = assertThrows(PlatformException.class, () -> sessions.turn("chat", id, request, actor));
            assertEquals(403, error.status());
            assertEquals(actor == user ? "SYS-APP-4031" : "APP_GUARD_DENIED", error.code());
            var view = sessions.get("chat", id, owner);
            assertEquals(List.of(), view.get("turns"));
            assertEquals(List.of(), view.get("messages"));
            assertEquals(1, ((Number) view.get("nextTurn")).intValue());
        }
        online.set(Json.read("""
                {"type":"CHAT","versionNo":2,"config":{"guard":{"roles":["OTHER_ROLE"]}}}
                """));
        assertEquals(403, assertThrows(PlatformException.class, () -> sessions.turn("chat", id, request, owner)).status());
        assertEquals(List.of(), sessions.get("chat", id, owner).get("turns"));
        assertEquals(403, assertThrows(PlatformException.class, () -> sessions.create("chat", owner)).status());
    }

    @Test
    void deniedSessionAuditSurvivesRollbackOfTheRequest() {
        var actor = new Actor("audit-test", "reader", Set.of("USER"), Map.of());
        String id = "s_" + UUID.randomUUID().toString().replace("-", "");
        assertThrows(PlatformException.class, () -> TracePostgresTest.store.atomic(() -> {
            TracePostgresTest.store.recordPortalSessionDenial(actor, "chat", id);
            throw new PlatformException(403, "SYS-AUTH-403", "会话访问被拒绝");
        }));
        assertEquals(List.of("SESSION_OUT_OF_SCOPE"), TracePostgresTest.db.queryForList(
                "select reason from engine.portal_session_denial where tenant_id=? and principal_id=? and session_id=?",
                String.class, actor.tenantId(), actor.principalId(), id));
    }

    @Test
    void turnsArePinnedOwnedIdempotentAndCarryPreviousRunMessages() throws Exception {
        var entry = Json.read("{\"modelEntryId\":1}");
        var snapshot =
                Json.tree(
                        Map.of(
                                "appCode",
                                "chat",
                                "type",
                                "CHAT",
                                "versionNo",
                                1,
                                "appVersionId",
                                1,
                                "config",
                                Map.of("modelEntryId", 1),
                                "dependencyVersions",
                                Map.of(
                                        "modelRefs",
                                        List.of(
                                                Map.of(
                                                        "modelEntryId",
                                                        1,
                                                        "entry",
                                                        entry,
                                                        "modelBindingRef",
                                                        Map.of(
                                                                "bindingId",
                                                                1,
                                                                "sha256",
                                                                Digest.sha256(
                                                                        Json.canonical(
                                                                                entry))))))));
        var observed = new java.util.concurrent.CopyOnWriteArrayList<JsonNode>();
        var clients =
                new RuntimeClients() {
                    @Override
                    public JsonNode get(String service, String path, Actor actor) {
                        return snapshot;
                    }

                    @Override
                    public JsonNode post(String service, String path, Object body, Actor actor) {
                        return Json.read(
                                "{\"inputTokens\":100,\"contextWindow\":10000,\"maxOutputTokens\":2048,\"tokenizer\":\"fixture\",\"exact\":false}");
                    }

                    @Override
                    public JsonNode chatStream(
                            Object body, Actor actor, java.util.function.Consumer<String> chunk) {
                        observed.add(Json.tree(body));
                        return Json.tree(
                                Map.of(
                                        "text",
                                        "remembered42",
                                        "toolCalls",
                                        List.of(),
                                        "usage",
                                        Map.of("totalTokens", 10)));
                    }
                };
        var agent = new AgentDriver(TracePostgresTest.store, clients, new ContextAssembler());
        var runs =
                SchedulerTestResources.runs(
                        TracePostgresTest.store,
                        clients,
                        new FlowDriver(TracePostgresTest.store, agent),
                        agent);
        var sessions = new ChatSessions(TracePostgresTest.store, clients, runs);
        String id = sessions.create("chat", TracePostgresTest.actor).get("sessionId").toString();
        var req = Json.read("{\"requestId\":\"first\",\"inputs\":{\"message\":\"fact42\"}}");
        var first = sessions.turn("chat", id, req, TracePostgresTest.actor);
        String runId = first.get("runId").toString();
        for (int i = 0;
                i < 200
                        && !runs.status(runId, TracePostgresTest.actor)
                                .get("status")
                                .equals("SUCCEEDED");
                i++) Thread.sleep(10);
        assertEquals("SUCCEEDED", runs.status(runId, TracePostgresTest.actor).get("status"));
        assertEquals(runId, sessions.turn("chat", id, req, TracePostgresTest.actor).get("runId"));
        var second =
                sessions.turn(
                        "chat",
                        id,
                        Json.read(
                                "{\"requestId\":\"second\",\"inputs\":{\"message\":\"what"
                                        + " fact\"}}"),
                        TracePostgresTest.actor);
        String secondId = second.get("runId").toString();
        for (int i = 0;
                i < 200
                        && !runs.status(secondId, TracePostgresTest.actor)
                                .get("status")
                                .equals("SUCCEEDED");
                i++) Thread.sleep(10);
        var actor = TracePostgresTest.actor;
        var usage = sessions.usage("chat", id, actor);
        assertEquals(2L, ((Number) usage.get("turns")).longValue());
        assertEquals(20L, ((Number) usage.get("totalTokens")).longValue());
        assertNull(usage.get("inputTokens")); // Older receipts can contain just a total.
        assertEquals(usage, sessions.usage("chat", id, actor));
        assertNull(usage.get("cacheHitPercent")); // Historical receipts have no cache information.
        var db = TracePostgresTest.db;
        String updateUsage = """
                update engine.model_invocation m set response=jsonb_set(m.response,'{usage}',?::jsonb)
                from engine.run r where m.run_id=r.id and r.public_id=?
                """;
        assertEquals(1, db.update(updateUsage, "{\"promptTokens\":8,\"cachedPromptTokens\":3,\"totalTokens\":10}", runId));
        assertNull(sessions.usage("chat", id, actor).get("cacheHitPercent"));
        assertEquals(1, db.update(updateUsage, "{\"promptTokens\":2,\"cachedPromptTokens\":1,\"totalTokens\":10}", secondId));
        assertEquals(40.0, ((Number) sessions.usage("chat", id, actor).get("cacheHitPercent")).doubleValue());

        String empty = sessions.create("chat", actor).get("sessionId").toString();
        assertEquals(0L, ((Number) sessions.usage("chat", empty, actor).get("turns")).longValue());
        assertThrows(PlatformException.class, () -> sessions.usage("chat", id,
                new Actor(actor.tenantId(), "other", Set.of("ADMIN"), Map.of())));
        assertEquals(2, observed.size());
        assertTrue(observed.get(1).path("messages").toString().contains("fact42"));
        assertTrue(observed.get(1).path("messages").toString().contains("remembered42"));
        assertEquals(
                "what fact",
                observed.get(1)
                        .path("messages")
                        .get(observed.get(1).path("manifest").path("currentUserIndex").asInt())
                        .path("content")
                        .asText());
        assertThrows(
                PlatformException.class,
                () ->
                        sessions.get(
                                "chat",
                                id,
                                new Actor("engine-test", "other", Set.of("ADMIN"), Map.of())));
    }

    @Test
    void disabledApplicationCannotStartANewTurnFromAnExistingSession() {
        var disabled = new java.util.concurrent.atomic.AtomicBoolean();
        var clients =
                new RuntimeClients() {
                    @Override
                    public JsonNode get(String service, String path, Actor actor) {
                        if (disabled.get())
                            throw new PlatformException(
                                    409, "APP_DISABLED", "application disabled");
                        return Json.read(
                                "{\"appCode\":\"chat\",\"type\":\"CHAT\",\"versionNo\":1}");
                    }
                };
        var sessions = new ChatSessions(TracePostgresTest.store, clients, null);
        String id = sessions.create("chat", TracePostgresTest.actor).get("sessionId").toString();
        disabled.set(true);
        assertThrows(
                PlatformException.class,
                () ->
                        sessions.turn(
                                "chat",
                                id,
                                Json.read(
                                        "{\"requestId\":\"new\",\"inputs\":{\"message\":\"must"
                                                + " refuse\"}}"),
                                TracePostgresTest.actor));
        assertEquals(
                0,
                TracePostgresTest.db.queryForObject(
                        "select count(*) from engine.chat_turn where session_id=?",
                        Integer.class,
                        id));
    }

    @Test
    void acceptedTurnRemainsReadableWhenApplicationIsDisabled() {
        var clients =
                new RuntimeClients() {
                    @Override
                    public JsonNode get(String service, String path, Actor actor) {
                        throw new AssertionError(
                                "Existing accepted work must not be rebound or blocked by current"
                                        + " publication");
                    }
                };
        String session = "s_accepted";
        TracePostgresTest.db.update(
                "insert into"
                    + " engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot,next_turn)"
                    + " values(?,'engine-test','alice','chat','{\"type\":\"CHAT\",\"versionNo\":1}',2)",
                session);
        long r = fixture.run();
        String id =
                TracePostgresTest.db.queryForObject(
                        "select public_id from engine.run where id=?", String.class, r);
        TracePostgresTest.db.update(
                "update engine.run set app_code='chat',status='SUCCEEDED' where id=?", r);
        TracePostgresTest.db.update(
                "insert into engine.chat_turn(session_id,turn_no,request_id,inputs,run_public_id)"
                        + " values(?,1,'existing','{\"message\":\"accepted\"}',?)",
                session,
                id);
        var runs = SchedulerTestResources.runs(TracePostgresTest.store, null, null, null);
        var sessions = new ChatSessions(TracePostgresTest.store, clients, runs);
        assertEquals(
                id,
                sessions.turn(
                                "chat",
                                session,
                                Json.read(
                                        "{\"requestId\":\"existing\",\"inputs\":{\"message\":\"accepted\"}}"),
                                TracePostgresTest.actor)
                        .get("runId"));
        assertEquals(
                1,
                TracePostgresTest.db.queryForObject(
                        "select count(*) from engine.chat_turn where session_id=?",
                        Integer.class,
                        session));
    }

    @Test
    void narrowedScopeCannotForwardHistoricalAnswerOrReserveAnotherTurn() {
        String session = "s_scope_narrowed";
        TracePostgresTest.db.update(
                "insert into"
                    + " engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot,next_turn)"
                    + " values(?,'engine-test','alice','chat','{\"type\":\"CHAT\",\"versionNo\":1}',2)",
                session);
        long source = fixture.run();
        String id =
                TracePostgresTest.db.queryForObject(
                        "select public_id from engine.run where id=?", String.class, source);
        TracePostgresTest.db.update(
                "update engine.run set"
                    + " app_code='chat',status='SUCCEEDED',output='{\"text\":\"contains protected B"
                    + " data\"}',guard_ctx=?::jsonb where id=?",
                Json.write(
                        Map.of(
                                "roles",
                                List.of("EDITOR"),
                                "attributes",
                                Map.of("region", List.of("A", "B")))),
                source);
        TracePostgresTest.db.update(
                "insert into engine.chat_turn(session_id,turn_no,request_id,inputs,run_public_id)"
                        + " values(?,1,'source','{\"message\":\"query A and B\"}',?)",
                session,
                id);
        var models = new java.util.concurrent.atomic.AtomicInteger();
        var clients =
                new RuntimeClients() {
                    @Override
                    public JsonNode get(String service, String path, Actor actor) {
                        return Json.read("{\"type\":\"CHAT\",\"versionNo\":1}");
                    }

                    @Override
                    public JsonNode chatStream(
                            Object body, Actor actor, java.util.function.Consumer<String> chunk) {
                        models.incrementAndGet();
                        throw new AssertionError("history must not leave the platform");
                    }
                };
        var agent = new AgentDriver(TracePostgresTest.store, clients, new ContextAssembler());
        var runs =
                SchedulerTestResources.runs(
                        TracePostgresTest.store,
                        clients,
                        new FlowDriver(TracePostgresTest.store, agent),
                        agent);
        var sessions = new ChatSessions(TracePostgresTest.store, clients, runs);
        var narrowed =
                new Actor("engine-test", "alice", Set.of("EDITOR"), Map.of("region", Set.of("A")));
        assertDoesNotThrow(
                () ->
                        ChatHistory.checkScope(
                                TracePostgresTest.store,
                                session,
                                "chat",
                                new Actor(
                                        "engine-test",
                                        "alice",
                                        Set.of("EDITOR"),
                                        Map.of("region", new LinkedHashSet<>(List.of("B", "A"))))));
        assertDoesNotThrow(
                () ->
                        ChatHistory.checkScope(
                                TracePostgresTest.store,
                                session,
                                "chat",
                                new Actor(
                                        "engine-test",
                                        "alice",
                                        Set.of("EDITOR", "READER"),
                                        Map.of("region", Set.of("A", "B", "C")))));
        assertThrows(
                PlatformException.class,
                () ->
                        ChatHistory.checkScope(
                                TracePostgresTest.store,
                                session,
                                "chat",
                                new Actor(
                                        "engine-test",
                                        "alice",
                                        Set.of("READER"),
                                        Map.of("region", Set.of("A", "B")))));
        var current =
                Map.<String, Object>of(
                        "tenant_id",
                        "engine-test",
                        "principal_id",
                        "alice",
                        "app_code",
                        "chat",
                        "snapshot",
                        Json.tree(Map.of("chatSession", Map.of("sessionId", session, "turnNo", 2))),
                        "guard_ctx",
                        Json.tree(
                                Map.of(
                                        "roles",
                                        List.of("EDITOR"),
                                        "attributes",
                                        Map.of("region", List.of("A")))));
        assertThrows(
                PlatformException.class, () -> ChatHistory.load(TracePostgresTest.store, current));
        var error =
                assertThrows(
                        PlatformException.class,
                        () ->
                                sessions.turn(
                                        "chat",
                                        session,
                                        Json.read(
                                                "{\"requestId\":\"narrowed\",\"inputs\":{\"message\":\"continue\"}}"),
                                        narrowed));
        assertEquals("CHAT_HISTORY_SCOPE_CHANGED", error.code());
        assertEquals(0, models.get());
        assertEquals(
                1,
                TracePostgresTest.db.queryForObject(
                        "select count(*) from engine.chat_turn where session_id=?",
                        Integer.class,
                        session));
        TracePostgresTest.db.update(
                "update engine.run set status='FAILED',error='{\"message\":\"protected B"
                        + " failure\"}' where id=?",
                source);
        assertThrows(
                PlatformException.class, () -> ChatHistory.load(TracePostgresTest.store, current));
        TracePostgresTest.db.update("update engine.run set guard_ctx='{}' where id=?", source);
        assertThrows(
                PlatformException.class,
                () ->
                        ChatHistory.checkScope(
                                TracePostgresTest.store, session, "chat", TracePostgresTest.actor));
    }
}
