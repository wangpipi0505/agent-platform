package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.agentplatform.bundle.BundleVerifier.SkillIdentity;
import cn.agentplatform.execution.ChatExecution;
import cn.agentplatform.execution.FrozenFlowExecution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "AGENT_FULL_EXECUTION_TEST_JDBC_URL",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:55495/full_execution")
final class FullExecutionCheckpointsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DIGEST = "sha256:" + "1".repeat(64);
    private static final String RUN = "run-0123456789abcdef0123";
    private static final String SESSION = "session-checkpoint";
    private static final List<Map<String, Object>> HISTORY = List.of(Map.of("role", "user", "content", "Inspect the fixture"));
    private final FullTaskJournal nodeA = new FullTaskJournal(FullExecutionCheckpointsTest::connect);
    private final FullTaskJournal nodeB = new FullTaskJournal(FullExecutionCheckpointsTest::connect);
    @TempDir Path work;

    @BeforeAll
    static void initializeDedicatedDatabase() throws Exception {
        try (var connection = connect(); var statement = connection.createStatement();
                var migration = FullExecutionCheckpointsTest.class.getResourceAsStream(
                        "/db/agent-runtime/V002__full_task_journal.sql")) {
            try (var row = statement.executeQuery("SELECT current_setting('server_version_num')::integer")) {
                row.next();
                assertEquals(16, row.getInt(1) / 10_000);
            }
            statement.execute("CREATE SCHEMA agent_runtime");
            statement.execute(new String(migration.readAllBytes(), UTF_8));
        }
    }

    @Test
    void takeoverRunsOnlyTheMissingModelRoundAndReusesTheAuthorizedReadFromPostgres() throws Exception {
        var scope = scope("a");
        nodeA.submit(scope, new FullTaskJournal.TaskInput("AGENT", "Inspect the fixture", JSON.createObjectNode()));
        var initial = nodeA.claim(scope.releaseId(), "primary", Duration.ofSeconds(2)).orElseThrow();
        var networkReads = new AtomicInteger();
        var firstRound = new AtomicInteger();
        var finalRound = new AtomicInteger();
        var committedToolMessage = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/lookup", exchange -> {
            try (exchange) {
                networkReads.incrementAndGet();
                byte[] body = "{\"zebra\":7.50,\"a\":3,\"mid\":\"observed\"}".getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var local = tools("query", server.getAddress().getPort());
            ChatExecution.ModelPort interrupted = (round, request, chunks) -> {
                if (round == 0) {
                    firstRound.incrementAndGet();
                    return toolAnswer("query");
                }
                committedToolMessage.set(request.messages().getLast().get("content").toString());
                throw new InstallRejected("TEST_PROCESS_STOP", "Terminate before the next model round returns");
            };
            var first = runtime(local, "query", interrupted, (context, tool, prepared, id) -> {
                throw new AssertionError("A read must use the local HTTP adapter");
            });
            var oldContext = context(scope, grant("query", Instant.now().plusSeconds(90)), nodeA, initial, DIGEST);
            rejected("TEST_PROCESS_STOP", () -> first.direct(oldContext, HISTORY));
            assertEquals(1, firstRound.get());
            assertEquals(1, networkReads.get());
            awaitExpiry(initial);

            var taken = nodeB.claim(scope.releaseId(), "replacement", Duration.ofSeconds(12)).orElseThrow();
            assertEquals(initial.generation() + 1, taken.generation());
            var newRuntime = runtime(local, "query", (round, request, chunks) -> {
                assertEquals(1, round);
                assertEquals(committedToolMessage.get(), request.messages().getLast().get("content"));
                finalRound.incrementAndGet();
                return answer("deterministic summary");
            }, (context, tool, prepared, id) -> { throw new AssertionError("A read must not use the write adapter"); });
            var renewed = grant("query", Instant.now().plusSeconds(180));
            rejected("FULL_TASK_LEASE_LOST", () -> first.direct(oldContext, HISTORY));
            rejected("TOOL_GRANT_EXPIRED", () -> newRuntime.direct(
                    context(scope, grant("query", Instant.EPOCH), nodeB, taken, DIGEST), HISTORY));
            rejected("FULL_CHECKPOINT_CONFLICT", () -> newRuntime.direct(
                    context(scope, renewed, nodeB, taken, "sha256:" + "9".repeat(64)), HISTORY));
            var replacement = context(scope, renewed, nodeB, taken, DIGEST);
            rejected("FULL_CHECKPOINT_CONFLICT", () -> newRuntime.direct(replacement,
                    List.of(Map.of("role", "user", "content", "Changed task input"))));
            rejected("FULL_CHECKPOINT_SCOPE_INVALID", () -> context(scope("b"), renewed, nodeB, taken, DIGEST));
            assertEquals("deterministic summary", newRuntime.direct(replacement, HISTORY));
            assertEquals("deterministic summary", newRuntime.direct(replacement, HISTORY));
            nodeB.finish(taken, answer("deterministic summary"));
            assertEquals(1, networkReads.get());
            assertEquals(1, firstRound.get());
            assertEquals(1, finalRound.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aFullWriteCannotFallBackToTheLiteWriteAdapter() throws Exception {
        var scope = scope("c");
        nodeA.submit(scope, new FullTaskJournal.TaskInput("AGENT", "Write once", JSON.createObjectNode()));
        var lease = nodeA.claim(scope.releaseId(), "worker", Duration.ofSeconds(12)).orElseThrow();
        var liteCalls = new AtomicInteger();
        var runtime = runtime(tools("write", 1), "write", (round, request, chunks) ->
                round == 0 ? toolAnswer("write") : answer("completed"), (context, tool, prepared, id) -> {
            liteCalls.incrementAndGet();
            return JSON.createObjectNode().put("approved", true);
        });
        var activeGrant = grant("write", Instant.now().plusSeconds(180));
        rejected("FULL_WRITE_ADAPTER_REQUIRED", () -> runtime.direct(
                context(scope, activeGrant, nodeA, lease, DIGEST), HISTORY));
        assertEquals(0, liteCalls.get());

        var lite = new RuntimeExecution.Context(scope.releaseId(), scope.userKey(), SESSION, RUN, 1, activeGrant);
        assertEquals("completed", runtime.direct(lite, HISTORY));
        assertEquals(1, liteCalls.get());
    }

    @Test
    void aFrozenFlowsFallbackCannotSwallowAnExpiredCheckpointLease() throws Exception {
        var scope = scope("d");
        nodeA.submit(scope, new FullTaskJournal.TaskInput("AGENT", "Check flow fence", JSON.createObjectNode()));
        var initial = nodeA.claim(scope.releaseId(), "original", Duration.ofMillis(550)).orElseThrow();
        awaitExpiry(initial);
        var flow = JSON.readTree("""
                {"definitionVersion":"1.0","trigger":"CHAT","entry":"start",
                 "nodes":[{"id":"start","type":"START"},{"id":"answer","type":"LLM",
                   "errorPolicy":{"onFail":"DEFAULT_VALUE","defaultValue":{"text":"unsafe fallback"}}},
                   {"id":"end","type":"END"}],
                 "edges":[{"from":"start","to":"answer"},{"from":"answer","to":"end"}],
                 "outputs":[{"name":"text","from":"${answer.output.text}"}],"joins":[],
                 "executionRules":{"parallel":false,"maxParallel":1,"cyclesForbidden":true}}
                """);
        var runtime = new RuntimeExecution("Test system prompt", "primary", Set.of("chat"),
                LocalTools.read(Map.of(), JSON.createObjectNode(), work), Map.of(),
                (round, request, chunks) -> { throw new AssertionError("A stale lease cannot call the model"); },
                Clock.systemUTC(), (context, tool, prepared, id) -> { throw new AssertionError("No write tool"); },
                new RuntimeExecution.Signals() {}, FrozenFlowExecution.compile(flow), flow, null, Set.of());
        var history = List.<Map<String, Object>>of(Map.of("role", "user", "content", "{}"));
        rejected("FULL_TASK_LEASE_LOST", () -> runtime.direct(
                context(scope, ScopedToolGrant.EMPTY, nodeA, initial, DIGEST), history));
    }

    private RuntimeExecution runtime(LocalTools tools, String code, ChatExecution.ModelPort model,
                                     RuntimeExecution.WriteDispatch writes) {
        return new RuntimeExecution("Test system prompt", "primary", Set.of("chat", "tools"), tools,
                Map.of(code, new SkillIdentity(code, 1, DIGEST)), model, Clock.systemUTC(), writes, new RuntimeExecution.Signals() {});
    }

    private LocalTools tools(String code, int port) throws Exception {
        boolean sideEffect = "write".equals(code);
        var tool = (ObjectNode) JSON.readTree("""
                {"type":"HTTP","invocationKind":"SYNC","authScheme":"NONE","timeoutMs":3000,
                 "inputSchema":{"type":"object"},"outputSchema":{"type":"object"}}
                """);
        tool.put("endpointRef", "tools." + code).put("path", sideEffect ? "/write" : "/lookup")
                .put("httpMethod", sideEffect ? "POST" : "GET");
        tool.putObject("execution").put("readonly", !sideEffect).put("sideEffect", sideEffect);
        var deployed = JSON.createObjectNode();
        deployed.putObject(code).put("origin", "http://127.0.0.1:" + port);
        return LocalTools.read(Map.of(code, tool), deployed, work);
    }

    private static RuntimeExecution.Context context(FullTaskJournal.TaskScope scope, ScopedToolGrant grant,
            FullTaskJournal journal, FullTaskJournal.Lease lease, String modelDigest) {
        var checkpoints = new FullExecutionCheckpoints(journal, lease, RUN, modelDigest);
        return new RuntimeExecution.Context(scope.releaseId(), scope.userKey(), SESSION, RUN, 1, grant, checkpoints);
    }

    private static ScopedToolGrant grant(String code, Instant expires) {
        return new ScopedToolGrant(Set.of(code), Map.of(), expires);
    }

    private static FullTaskJournal.TaskScope scope(String digit) {
        return new FullTaskJournal.TaskScope("sha256:" + digit.repeat(64), "alice", "task-checkpoint");
    }

    private static ObjectNode answer(String text) {
        var reply = JSON.createObjectNode().put("text", text);
        reply.putArray("toolCalls");
        return reply;
    }

    private static JsonNode toolAnswer(String code) {
        var reply = answer("");
        reply.withArray("toolCalls").addObject().put("id", "call-1").put("name", code).putObject("arguments");
        return reply;
    }

    private static void awaitExpiry(FullTaskJournal.Lease lease) throws SQLException {
        try (var connection = connect(); var wait = connection.prepareStatement(
                "SELECT pg_sleep(GREATEST(0, extract(epoch FROM (?::timestamptz - clock_timestamp()))) + 0.015)")) {
            wait.setObject(1, OffsetDateTime.ofInstant(lease.leaseUntil(), ZoneOffset.UTC));
            wait.executeQuery().close();
        }
    }

    private static Connection connect() throws SQLException {
        var connection = DriverManager.getConnection(System.getenv("AGENT_FULL_EXECUTION_TEST_JDBC_URL"), "postgres", "");
        try (var statement = connection.createStatement()) {
            statement.execute("SET search_path TO agent_runtime");
        }
        return connection;
    }

    private static void rejected(String code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(InstallRejected.class, action).code());
    }
}
