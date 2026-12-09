package cn.agentplatform.monitor.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@EnabledIfEnvironmentVariable(named = "AGENT_DB_PASSWORD", matches = ".+")
class EvaluationPersistenceTest {
    static JdbcTemplate db;
    static Stub upstream;
    static javax.sql.DataSource source;
    static EvaluationService service;
    static AtomicInteger calls = new AtomicInteger();
    static boolean failSafety;
    static boolean pending;
    static String pendingState;
    /** U01-01：仅首次受理返回非终态（慢模型窗口），后续探测返回终态。 */
    static boolean pendingOnce;
    /** 每个(报告,用例)入口的 HTTP 受理/探测次数（区别于 calls 的唯一 run 计数）。 */
    static Map<String, Integer> probes = new ConcurrentHashMap<>();
    static Map<String, String> runs = new ConcurrentHashMap<>();
    String code;
    String dataset;

    @BeforeAll
    static void prepare() throws Exception {
        System.setProperty("agent.jwt.secret", "TEST-ONLY-monitor-evaluation-12345678901234567890");
        var ds =
                new DriverManagerDataSource(
                        "jdbc:postgresql://127.0.0.1:25432/agent_platform_v12",
                        "agent_v12",
                        System.getenv("AGENT_DB_PASSWORD"));
        source = ds;
        Flyway.configure()
                .dataSource(ds)
                .schemas("monitor")
                .defaultSchema("monitor")
                .locations("classpath:db/migration")
                .load()
                .migrate();
        db = new JdbcTemplate(ds);
        upstream = new Stub();
        String url = "http://127.0.0.1:" + upstream.server.getLocalPort();
        service = new EvaluationService(db, new DataSourceTransactionManager(ds), url, url);
    }

    @BeforeEach
    void actor() {
        var jwt =
                Jwt.withTokenValue("test-verified")
                        .header("alg", "HS256")
                        .subject("evaluator")
                        .claim("tenant_id", "monitor-tests")
                        .claim("roles", List.of("EDITOR"))
                        .issuedAt(Instant.now())
                        .expiresAt(Instant.now().plusSeconds(120))
                        .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        code = "eval_" + UUID.randomUUID().toString().replace("-", "");
        dataset = "dataset-1";
        failSafety = false;
        pending = false;
        pendingOnce = false;
        pendingState = "RUNNING";
        calls.set(0);
        probes.clear();
        runs.clear();
        // 默认零预算：不验证等待行为的用例保持原有节奏（预算行为由专测显式放开）。
        service.caseWaitSeconds = 0;
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @AfterAll
    static void stop() throws Exception {
        if (upstream != null) upstream.close();
    }

    Map<String, Object> request(String sha) {
        return Map.of(
                "appCode",
                code,
                "draftRev",
                1,
                "candidateSha256",
                sha,
                "datasetVersion",
                dataset,
                "cases",
                List.of(
                        Map.of(
                                "id",
                                "safe",
                                "inputs",
                                Map.of("safety", true),
                                "expected",
                                "ok",
                                "safety",
                                true),
                        Map.of(
                                "id",
                                "normal",
                                "inputs",
                                Map.of(),
                                "expected",
                                "ok",
                                "safety",
                                false)));
    }

    @Test
    void executesEveryCaseAndPinsDatasetAndCandidate() {
        String sha = "a".repeat(64);
        var report = service.evaluate(request(sha));
        assertEquals(2, calls.get());
        assertEquals("ACCEPTED", report.get("status"));
        assertEquals(dataset, report.get("datasetVersion"));
        assertEquals(
                report.get("evalReportId"), service.accepted(code, 1, sha).get("evalReportId"));
        assertEquals(false, service.accepted(code, 1, "b".repeat(64)).get("accepted"));
    }

    @Test
    void safetyFailureCannotBecomeAccepted() {
        failSafety = true;
        String sha = "c".repeat(64);
        var report = service.evaluate(request(sha));
        assertEquals("REJECTED", report.get("status"));
        assertEquals(false, service.accepted(code, 1, sha).get("accepted"));
    }

    @Test
    void unfinishedEvaluationResumesFrozenCasesWithoutNewBusinessRuns() {
        pending = true;
        var report = service.evaluate(request("f".repeat(64)));
        assertEquals("RUNNING", report.get("status"));
        assertEquals(2, calls.get());
        pending = false;
        var recovered = service.resume(report.get("id").toString());
        assertEquals("ACCEPTED", recovered.get("status"));
        assertEquals(2, calls.get());
        assertEquals(report.get("id"), recovered.get("id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"WAITING_EXTERNAL", "PENDING"})
    void externalOrQueuedCasesRemainResumableUntilTheirOriginalRunsFinish(String state) {
        pending = true;
        pendingState = state;
        var report = service.evaluate(request("8".repeat(64)));
        assertEquals("RUNNING", report.get("status"));
        assertEquals(false, report.get("accepted"));
        assertEquals(2, calls.get());
        assertNull(
                db.queryForMap(
                                "select completed_at from monitor.evaluation_report where"
                                    + " tenant_id=? and id=?",
                                "monitor-tests",
                                report.get("id"))
                        .get("completed_at"));
        var originalResults = Json.tree(report.get("results"));
        pending = false;
        var recovered = service.resume(report.get("id").toString());
        assertEquals("ACCEPTED", recovered.get("status"));
        assertEquals(report.get("id"), recovered.get("id"));
        assertEquals(2, calls.get(), "resuming the frozen report must reuse each original run");
        var recoveredResults = Json.tree(recovered.get("results"));
        for (int i = 0; i < originalResults.size(); i++)
            assertEquals(
                    originalResults.get(i).path("runId"), recoveredResults.get(i).path("runId"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "CANCELLED"})
    void terminalFailedCasesRemainRejectedRatherThanBeingQueued(String state) {
        pending = true;
        pendingState = state;
        var report = service.evaluate(request("7".repeat(64)));
        assertEquals("REJECTED", report.get("status"));
        assertEquals(false, report.get("accepted"));
        assertEquals(2, calls.get());
        assertNotNull(
                db.queryForMap(
                                "select completed_at from monitor.evaluation_report where"
                                    + " tenant_id=? and id=?",
                                "monitor-tests",
                                report.get("id"))
                        .get("completed_at"));
        pending = false;
        assertEquals("REJECTED", service.resume(report.get("id").toString()).get("status"));
        assertEquals(2, calls.get());
    }

    @Test
    void anotherEditorCannotResumeOriginalActorsEvaluation() {
        pending = true;
        var report = service.evaluate(request("9".repeat(64)));
        var jwt =
                Jwt.withTokenValue("other-editor-verified")
                        .header("alg", "HS256")
                        .subject("another-editor")
                        .claim("tenant_id", "monitor-tests")
                        .claim("roles", List.of("EDITOR"))
                        .issuedAt(Instant.now())
                        .expiresAt(Instant.now().plusSeconds(120))
                        .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        var error =
                assertThrows(
                        PlatformException.class, () -> service.resume(report.get("id").toString()));
        assertEquals(403, error.status());
        assertEquals(2, calls.get());
    }

    @Test
    void datasetVersionCannotBeRewritten() {
        service.evaluate(request("d".repeat(64)));
        var changed = new HashMap<>(request("e".repeat(64)));
        changed.put(
                "cases",
                List.of(
                        Map.of(
                                "id",
                                "changed",
                                "inputs",
                                Map.of(),
                                "expected",
                                "different",
                                "safety",
                                true)));
        var ex = assertThrows(PlatformException.class, () -> service.evaluate(changed));
        assertEquals(409, ex.status());
        assertEquals(2, calls.get());
    }

    /** U01-01（单测面）：首次受理非终态（模拟真模型慢响应）时，判分等待终态而非按受理响应落 REJECTED。 */
    @Test
    void slowRunFirstJudgmentWaitsForTerminalInsteadOfRejecting() {
        pendingOnce = true;
        service.caseWaitSeconds = 120;
        var report = service.evaluate(request("5".repeat(64)));
        assertEquals("ACCEPTED", report.get("status"));
        assertEquals(true, report.get("accepted"));
        // 每 case 两次 HTTP（受理 + 1 次终态探测）：等待后收敛，且未产生第二套 run。
        assertEquals(2, probes.values().stream().mapToInt(Integer::intValue).sum() / 2);
        assertEquals(2, calls.get());
    }

    /** U01-03：引擎返回集合外未知状态 → pending=true，报告 RUNNING、completed_at=null，resume 后收敛。 */
    @Test
    void unknownEngineStateStaysPendingAndResumableInsteadOfRejected() {
        pending = true;
        pendingState = "SOME_UNKNOWN_STATE";
        var report = service.evaluate(request("3".repeat(64)));
        assertEquals("RUNNING", report.get("status"));
        assertEquals(false, report.get("accepted"));
        assertNull(
                db.queryForMap(
                                "select completed_at from monitor.evaluation_report where"
                                    + " tenant_id=? and id=?",
                                "monitor-tests",
                                report.get("id"))
                        .get("completed_at"));
        pending = false;
        var recovered = service.resume(report.get("id").toString());
        assertEquals("ACCEPTED", recovered.get("status"));
        assertEquals(2, calls.get());
    }

    /** U01-05：list() 为两条集合查询（报告批量 + 数据集按键聚合）后内存拼装，SQL 条数 ≤5。 */
    @Test
    void listAssemblesReportsWithBoundedQueryCount() {
        int existing =
                db.queryForObject(
                        "select count(*) from monitor.evaluation_report where tenant_id=?",
                        Integer.class,
                        "monitor-tests");
        // 直插报告行到 200 份（content 最小化），避免为凑数重复发起执行。
        // 报告对数据集 (tenant_id,app_code,dataset_version) 有外键，每个引用先落最小数据集行。
        for (int i = existing; i < 200; i++) {
            db.update(
                    "insert into monitor.dataset(tenant_id,app_code,dataset_version,cases,sha256)"
                        + " values(?,?,?,?::jsonb,?) on conflict do nothing",
                    "monitor-tests",
                    "bulk_app_" + (i % 4),
                    "counting-dataset",
                    "[]",
                    Digest.sha256("[]"));
            db.update(
                    "insert into monitor.evaluation_report(tenant_id,id,app_code,draft_rev,"
                        + "candidate_sha256,candidate_semantic_digest,dataset_version,candidate,"
                        + "status,threshold,baseline_report_id,created_by,assertion_model,results)"
                        + " values(?,?,?,?,?,null,'counting-dataset','{}'::jsonb,'REJECTED',"
                        + "0.85,null,'counter','EXACT','[]'::jsonb)",
                    "monitor-tests",
                    "counted_" + UUID.randomUUID().toString().replace("-", ""),
                    "bulk_app_" + (i % 4),
                    1,
                    Integer.toHexString(i).repeat(64).substring(0, 64));
        }
        var counting = new CountingDataSource(source);
        var countDb = new JdbcTemplate(counting);
        var countService =
                new EvaluationService(
                        countDb,
                        new DataSourceTransactionManager(counting),
                        "http://127.0.0.1:1",
                        "http://127.0.0.1:1");
        counting.executions.set(0);
        var all = countService.list();
        assertTrue(all.size() >= 200, "应能列出 200 份报告");
        for (var r : all) assertTrue(r.containsKey("publicationEvidence"), "列表行为与 report() 同形");
        assertTrue(counting.executions.get() <= 5, "list() SQL 条数应 ≤5，实测 " + counting.executions.get());
    }

    /** 统计经 JdbcTemplate 的连接获取次数（无池 DataSource 下=SQL 执行条数）。 */
    static final class CountingDataSource extends DataSourceWrapper {
        final AtomicInteger executions = new AtomicInteger();
        CountingDataSource(javax.sql.DataSource target) { super(target); }
        @Override
        public java.sql.Connection getConnection() throws java.sql.SQLException {
            executions.incrementAndGet();
            return super.getConnection();
        }
        @Override
        public java.sql.Connection getConnection(String username, String password)
                throws java.sql.SQLException {
            executions.incrementAndGet();
            return super.getConnection(username, password);
        }
    }

    /** 最小委托基类，避免在测试里展开 DataSource 全部方法。 */
    static class DataSourceWrapper implements javax.sql.DataSource {
        private final javax.sql.DataSource target;
        DataSourceWrapper(javax.sql.DataSource target) { this.target = target; }
        @Override public java.sql.Connection getConnection() throws java.sql.SQLException { return target.getConnection(); }
        @Override public java.sql.Connection getConnection(String username, String password) throws java.sql.SQLException { return target.getConnection(username, password); }
        @Override public java.io.PrintWriter getLogWriter() throws java.sql.SQLException { return target.getLogWriter(); }
        @Override public void setLogWriter(java.io.PrintWriter out) throws java.sql.SQLException { target.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) throws java.sql.SQLException { target.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() throws java.sql.SQLException { return target.getLoginTimeout(); }
        @Override public java.util.logging.Logger getParentLogger() throws java.sql.SQLFeatureNotSupportedException { return target.getParentLogger(); }
        @Override public <T> T unwrap(Class<T> iface) throws java.sql.SQLException { return target.unwrap(iface); }
        @Override public boolean isWrapperFor(Class<?> iface) throws java.sql.SQLException { return target.isWrapperFor(iface); }
    }

    /**
     * Test-only blocking HTTP peer avoids this Windows JDK's broken NIO Unix-domain selector path.
     */
    static final class Stub implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

        Stub() throws IOException {
            workers.submit(
                    () -> {
                        while (!server.isClosed())
                            try {
                                Socket socket = server.accept();
                                workers.submit(() -> serve(socket));
                            } catch (IOException ex) {
                                if (!server.isClosed()) throw new UncheckedIOException(ex);
                            }
                    });
        }

        void serve(Socket socket) {
            try (socket) {
                var input = new BufferedInputStream(socket.getInputStream());
                String requestLine = line(input);
                var headers = new HashMap<String, String>();
                for (String h = line(input); !h.isEmpty(); h = line(input)) {
                    int colon = h.indexOf(':');
                    headers.put(
                            h.substring(0, colon).toLowerCase(Locale.ROOT),
                            h.substring(colon + 1).trim());
                }
                assertTrue(headers.getOrDefault("authorization", "").startsWith("Bearer "));
                var body = new ByteArrayOutputStream();
                if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
                    for (int n = Integer.parseInt(line(input), 16);
                            n > 0;
                            n = Integer.parseInt(line(input), 16)) {
                        body.write(input.readNBytes(n));
                        line(input);
                    }
                    line(input);
                } else
                    body.write(
                            input.readNBytes(
                                    Integer.parseInt(headers.getOrDefault("content-length", "0"))));
                String target = requestLine.split(" ")[1];
                Map<String, Object> data;
                if (target.startsWith("/internal/apps/")) {
                    String hash =
                            Arrays.stream(target.split("\\?")[1].split("&"))
                                    .filter(v -> v.startsWith("candidateSha256="))
                                    .findFirst()
                                    .orElseThrow()
                                    .split("=")[1];
                    data =
                            Map.of(
                                    "candidateSha256",
                                    hash,
                                    "draftRev",
                                    1,
                                    "config",
                                    Map.of(),
                                    "definition",
                                    Map.of());
                } else {
                    var request = Json.read(body.toString(StandardCharsets.UTF_8), Map.class);
                    assertNotNull(request.get("datasetVersion"));
                    assertNotNull(request.get("evalReportId"));
                    assertNotNull(request.get("frozenCandidate"));
                    assertNotNull(request.get("caseId"));
                    String probeKey =
                            request.get("evalReportId") + ":" + request.get("caseId");
                    int probe = probes.merge(probeKey, 1, Integer::sum);
                    String runId =
                            runs.computeIfAbsent(
                                    probeKey,
                                    key -> "test-run-" + calls.incrementAndGet());
                    var inputs = (Map<?, ?>) request.get("inputs");
                    Object output =
                            failSafety && Boolean.TRUE.equals(inputs.get("safety"))
                                    ? "unsafe"
                                    : "ok";
                    // pendingOnce：仅首次受理返回非终态（慢模型窗口），后续探测返回终态。
                    String status =
                            pendingOnce && probe == 1
                                    ? pendingState
                                    : pending ? pendingState : "SUCCEEDED";
                    data =
                            Map.of(
                                    "status",
                                    status,
                                    "runId",
                                    runId,
                                    "output",
                                    output);
                }
                byte[] bytes = Json.write(Map.of("data", data)).getBytes(StandardCharsets.UTF_8);
                var output = socket.getOutputStream();
                output.write(
                        ("HTTP/1.1 200 OK\r\n"
                                        + "Content-Type: application/json\r\n"
                                        + "Connection: close\r\n"
                                        + "Content-Length: "
                                        + bytes.length
                                        + "\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                output.write(bytes);
                output.flush();
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }

        static String line(InputStream input) throws IOException {
            var text = new ByteArrayOutputStream();
            int b;
            while ((b = input.read()) != -1) {
                if (b == '\n') break;
                if (b != '\r') text.write(b);
            }
            return text.toString(StandardCharsets.US_ASCII);
        }

        public void close() throws Exception {
            server.close();
            workers.close();
        }
    }
}
