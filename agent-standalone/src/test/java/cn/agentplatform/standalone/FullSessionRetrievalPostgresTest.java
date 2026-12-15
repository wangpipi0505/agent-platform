package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfEnvironmentVariable(named = "AGENT_FULL_RETRIEVAL_TEST", matches = "local-pg16-55497")
final class FullSessionRetrievalPostgresTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC);
    private static final long ACTIVE = CLOCK.millis() + 86_400_000;
    private static final String TENANT = "retrieval-tenant";
    private static final String APP = "retrieval-app";
    private static final String RELEASE = "sha256:" + "a".repeat(64);
    private static final RuntimeInstaller.Installation INSTALL = new RuntimeInstaller.Installation(TENANT, APP, RELEASE,
            "sha256:" + "b".repeat(64), "sha256:" + "c".repeat(64), "full", 1, true);
    @TempDir static Path work;
    private static ObjectNode config;
    private static LocalSessionAssets first;

    @BeforeAll
    static void initializeFullDatabase() throws Exception {
        Files.writeString(work.resolve("postgres.secret"), System.getenv("AGENT_FULL_RETRIEVAL_TEST_PASSWORD"));
        config = JSON.createObjectNode().put("host", "127.0.0.1").put("port", 55497).put("user", "postgres")
                .put("database", "full_retrieval").put("secretRef", "file:postgres.secret").put("sslMode", "disable");
        var postgres = FullPostgres.read(config, work);
        postgres.prepare(INSTALL);
        first = new LocalSessionAssets(postgres, INSTALL, CLOCK);
    }

    @Test
    void fullSearchUsesTheSessionIndexAndBothCandidateBounds() throws Exception {
        session("deep", TENANT, APP, "Alice", ACTIVE);
        session("dense-events", TENANT, APP, "Alice", ACTIVE);
        try (var connection = connect(); var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO runtime_event (session_id,seq,type,occurred_at,data)
                    SELECT 'deep',seq,CASE WHEN seq % 3=0 THEN 'user/message' ELSE 'tool/start' END,1,
                        jsonb_build_object('text', CASE seq WHEN 6900 THEN 'Full anchor-深层记录'
                            WHEN 3000 THEN 'outside message window' ELSE 'same scope filler' END)::text
                    FROM generate_series(1,10000) seq
                    """);
            statement.executeUpdate("""
                    INSERT INTO runtime_event (session_id,seq,type,occurred_at,data)
                    SELECT 'dense-events',seq,CASE WHEN seq IN (1808,1810) THEN 'assistant/message' ELSE 'tool/start' END,1,
                        jsonb_build_object('text', CASE seq WHEN 1808 THEN 'outside event window'
                            WHEN 1810 THEN 'event window boundary' ELSE 'internal sentinel' END)::text
                    FROM generate_series(1,10000) seq
                    """);
        }
        for (int scope = 0; scope < 4; scope++) {
            String other = "unrelated-" + scope;
            session(other, TENANT, APP, "Bob", ACTIVE);
            try (var connection = connect(); var seed = connection.prepareStatement("""
                    INSERT INTO runtime_event (session_id,seq,type,occurred_at,data)
                    SELECT ?,seq,'user/message',1,'{"text":"irrelevant record"}' FROM generate_series(1,20000) seq
                    """)) {
                seed.setString(1, other);
                seed.executeUpdate();
            }
        }
        try (var connection = connect(); var analyze = connection.createStatement()) {
            analyze.execute("ANALYZE runtime_event");
        }

        var row = first.retrieve("Alice", "deep", null, "full ANCHOR-深层记录", 5).path("items").path(0);
        assertEquals(6900, row.path("seq").asLong());
        assertEquals("user", row.path("role").asText());
        assertTrue(first.retrieve("Alice", "deep", null, "outside message window", 5).path("items").isEmpty());
        assertTrue(first.retrieve("Alice", "dense-events", null, "outside event window", 5).path("items").isEmpty());
        assertTrue(first.retrieve("Alice", "dense-events", null, "internal sentinel", 5).path("items").isEmpty());
        assertEquals(1810, first.retrieve("Alice", "dense-events", null, "event window boundary", 5)
                .path("items").path(0).path("seq").asLong());

        var plan = explain("deep", "anchor");
        var index = plan.findValues("Index Name").stream()
                .filter(name -> "runtime_event_pkey".equals(name.asText())).findAny();
        assertTrue(index.isPresent(), plan.toPrettyString());
        var scans = indexScans(plan);
        assertTrue(scans.contains(new IndexScan(LocalSessionAssets.FULL_EVENT_WINDOW, 1)), plan.toPrettyString());
        assertTrue(scans.contains(new IndexScan(1, LocalSessionAssets.FULL_MESSAGE_WINDOW)), plan.toPrettyString());
    }

    @Test
    void longInputsBoundDecodingSnippetSizeAndTheSerializedPayload() throws Exception {
        session("bounded", TENANT, APP, "Alice", ACTIVE);
        message("bounded", 1, "user/message", "too large " + "x".repeat(LocalSessionAssets.FULL_MESSAGE_BYTES));
        message("bounded", 2, "assistant/message", "x".repeat(90_000) + " query at end");
        for (int seq = 3; seq <= 22; seq++) {
            message("bounded", seq, "user/message", "escaped " + String.valueOf((char) 1).repeat(390));
        }
        assertTrue(first.retrieve("Alice", "bounded", null, "too large", 20).path("items").isEmpty());
        assertTrue(first.retrieve("Alice", "bounded", null, "query at end", 1).path("items").path(0)
                .path("text").asText().endsWith("query at end"));
        var output = first.retrieve("Alice", "bounded", null, "escaped", 20);
        int count = output.path("items").size();
        assertTrue(count > 1 && count < 20);
        assertTrue(output.toString().getBytes(UTF_8).length <= LocalSessionAssets.FULL_RETRIEVAL_BYTES);
        assertEquals(22, output.path("items").path(0).path("seq").asLong());
        assertTrue(output.path("items").path(0).path("text").asText().length() <= 384);
        assertEquals(400, assertThrows(RequestRejected.class,
                () -> first.retrieve("Alice", "bounded", null, "x".repeat(257), 20)).status());
    }

    @Test
    void scopesConcurrentSearchesAndRejectsExpiredForeignOrUnboundSessions() throws Exception {
        session("alpha", TENANT, APP, "Alice", ACTIVE);
        session("beta", TENANT, APP, "Bob", ACTIVE);
        session("second-alice", TENANT, APP, "Alice", ACTIVE);
        session("foreign-tenant", "another-tenant", APP, "Alice", ACTIVE);
        session("foreign-app", TENANT, "another-app", "Alice", ACTIVE);
        session("expired", TENANT, APP, "Alice", CLOCK.millis());
        session("private-task", TENANT, APP, "Alice", ACTIVE);
        message("alpha", 1, "user/message", "shared alpha-only");
        message("beta", 1, "user/message", "shared beta-only");
        message("second-alice", 1, "user/message", "shared second-alice-only");
        message("private-task", 1, "assistant/message", "shared task-only");
        String alpha = turn("alpha", "a");
        String secondAlice = turn("second-alice", "b");
        String task = turn("private-task", "c");
        try (var connection = connect(); var insert = connection.prepareStatement("""
                INSERT INTO runtime_task (task_id,session_id,run_id,tenant,app_code,user_key,request_id,goal)
                VALUES ('task-example','private-task',?,?,?,'Alice','task-request','fixture')
                """)) {
            insert.setString(1, task);
            insert.setString(2, TENANT);
            insert.setString(3, APP);
            insert.executeUpdate();
        }

        notFound("alice", "alpha", null);
        notFound("Bob", "alpha", null);
        notFound("Alice", "foreign-tenant", null);
        notFound("Alice", "foreign-app", null);
        notFound("Alice", "expired", null);
        notFound("Alice", "alpha", secondAlice);
        notFound("Alice", "private-task", null);
        assertEquals("shared task-only", text(first, "Alice", "private-task", task));
        assertEquals("shared alpha-only", text(first, "Alice", "alpha", alpha));

        var secondPostgres = FullPostgres.read(config, work);
        secondPostgres.check(INSTALL);
        var second = new LocalSessionAssets(secondPostgres, INSTALL, CLOCK);
        try (var workers = Executors.newFixedThreadPool(6)) {
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<String>>();
            for (int index = 0; index < 24; index++) {
                boolean alice = index % 2 == 0;
                futures.add(workers.submit(() -> {
                    start.await();
                    return alice ? text(first, "Alice", "alpha", null) : text(second, "Bob", "beta", null);
                }));
            }
            start.countDown();
            for (int index = 0; index < futures.size(); index++) {
                assertEquals(index % 2 == 0 ? "shared alpha-only" : "shared beta-only", futures.get(index).get(6, TimeUnit.SECONDS));
            }
        }
        try (var connection = connect(); var expire = connection.prepareStatement("UPDATE runtime_session SET expires_at=? WHERE session_id='alpha'")) {
            expire.setLong(1, CLOCK.millis());
            expire.executeUpdate();
        }
        notFound("Alice", "alpha", null);
        assertEquals("shared beta-only", text(second, "Bob", "beta", null));
    }

    private static JsonNode explain(String session, String text) throws Exception {
        try (var connection = connect(); var prepare = connection.prepareStatement(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + LocalSessionAssets.FULL_RETRIEVAL_SQL)) {
            prepare.setString(1, session);
            prepare.setString(2, text);
            prepare.setInt(3, 5);
            try (var row = prepare.executeQuery()) {
                assertTrue(row.next());
                return JSON.readTree(row.getString(1)).path(0).path("Plan");
            }
        }
    }

    private record IndexScan(int rows, int loops) {}

    private static List<IndexScan> indexScans(JsonNode node) {
        var scans = new ArrayList<IndexScan>();
        if ("runtime_event_pkey".equals(node.path("Index Name").asText())) {
            scans.add(new IndexScan(node.path("Actual Rows").asInt(), node.path("Actual Loops").asInt()));
        }
        for (var child : node.path("Plans")) scans.addAll(indexScans(child));
        return scans;
    }

    private static void notFound(String user, String session, String run) {
        assertEquals(404, assertThrows(RequestRejected.class, () ->
                first.retrieve(user, session, run, "shared", 5)).status());
    }

    private static String text(LocalSessionAssets assets, String user, String session, String run) throws SQLException {
        var entries = assets.retrieve(user, session, run, "shared", 5).path("items");
        assertEquals(1, entries.size());
        return entries.path(0).path("text").asText();
    }

    private static void session(String id, String tenant, String app, String user, long expires) throws SQLException {
        try (var connection = connect(); var create = connection.prepareStatement("""
                INSERT INTO runtime_session (session_id,tenant,app_code,user_key,created_at,expires_at) VALUES (?,?,?,?,?,?)
                """)) {
            create.setString(1, id);
            create.setString(2, tenant);
            create.setString(3, app);
            create.setString(4, user);
            create.setLong(5, CLOCK.millis());
            create.setLong(6, expires);
            create.executeUpdate();
        }
    }

    private static String turn(String session, String hex) throws SQLException {
        String run = "r_" + hex.repeat(32);
        try (var connection = connect(); var create = connection.prepareStatement("""
                INSERT INTO runtime_turn (run_id,session_id,turn_no,request_id,input,status,model_id,
                   model_config_digest,release_id,release_content_digest)
                VALUES (?,?,1,'request','fixture','SUCCEEDED','model',?,?,?)
                """)) {
            create.setString(1, run);
            create.setString(2, session);
            create.setString(3, RELEASE);
            create.setString(4, RELEASE);
            create.setString(5, INSTALL.contentDigest());
            create.executeUpdate();
        }
        return run;
    }

    private static void message(String session, int seq, String type, String text) throws SQLException {
        try (var connection = connect(); var create = connection.prepareStatement("""
                INSERT INTO runtime_event (session_id,seq,type,occurred_at,data)
                VALUES (?,?,?,?,jsonb_build_object('text',?::text)::text)
                """)) {
            create.setString(1, session);
            create.setInt(2, seq);
            create.setString(3, type);
            create.setLong(4, CLOCK.millis());
            create.setString(5, text);
            create.executeUpdate();
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:55497/full_retrieval?currentSchema=agent_runtime",
                "postgres", System.getenv("AGENT_FULL_RETRIEVAL_TEST_PASSWORD"));
    }
}
