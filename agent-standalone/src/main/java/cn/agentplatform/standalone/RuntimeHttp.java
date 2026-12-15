package cn.agentplatform.standalone;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.Closeable;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class RuntimeHttp implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int MAX_REQUEST_BYTES = 64 * 1024;
    private static final int SSE_PAGE = 200;
    private static final long SSE_HEARTBEAT_NANOS = 15_000_000_000L;
    private final HttpServer server;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore streams = new Semaphore(40);
    private final HostAccess guard;
    private final SessionState sessions;
    private final String code;
    private final String modelId;
    private final String modelDigest;
    private final boolean agentTasksEnabled;
    private final Answer model;
    private final RuntimeExecution runtime;
    private final String planMode;
    private final Clock clock;
    private final RuntimeMaintenance maintenance;
    private final LocalSessionAssets assets;
    private final Consumer<String> completeRun;
    private final FullTaskScheduler fullTasks;
    private final FullWriteDispatch fullWrites;
    private final Semaphore documentUploads = new Semaphore(2);

    @FunctionalInterface
    interface Answer {
        String respond(List<Map<String, Object>> messages);
    }

    @FunctionalInterface
    private interface EventSource {
        List<SessionState.Event> read(long after, int limit) throws SQLException;
    }

    RuntimeHttp(HttpServer server, HostAccess guard, SessionState sessions, String code, String modelId,
            String modelDigest, boolean agentTasksEnabled, Answer model) {
        this(server, guard, sessions, code, modelId, modelDigest, agentTasksEnabled, model, null, "off",
                Clock.systemUTC(), null, null, run -> {}, null, null);
    }

    RuntimeHttp(HttpServer server, HostAccess guard, SessionState sessions, String code, String modelId,
            String modelDigest, String planMode, RuntimeExecution runtime, Clock clock, RuntimeMaintenance maintenance,
            LocalSessionAssets assets, Consumer<String> completeRun) {
        this(server, guard, sessions, code, modelId, modelDigest, planMode, runtime, clock, maintenance,
                assets, completeRun, null, null);
    }

    RuntimeHttp(HttpServer server, HostAccess guard, SessionState sessions, String code, String modelId,
            String modelDigest, String planMode, RuntimeExecution runtime, Clock clock, RuntimeMaintenance maintenance,
            LocalSessionAssets assets, Consumer<String> completeRun, FullTaskJournal journal) {
        this(server, guard, sessions, code, modelId, modelDigest, planMode, runtime, clock, maintenance,
                assets, completeRun, journal, null);
    }

    RuntimeHttp(HttpServer server, HostAccess guard, SessionState sessions, String code, String modelId,
            String modelDigest, String planMode, RuntimeExecution runtime, Clock clock, RuntimeMaintenance maintenance,
            LocalSessionAssets assets, Consumer<String> completeRun, FullTaskJournal journal, FullWriteDispatch fullWrites) {
        this(server, guard, sessions, code, modelId, modelDigest, true, null, runtime, planMode, clock, maintenance,
                assets, completeRun, journal, fullWrites);
    }

    private RuntimeHttp(HttpServer server, HostAccess guard, SessionState sessions, String code, String modelId,
            String modelDigest, boolean agentTasksEnabled, Answer model, RuntimeExecution runtime, String planMode,
            Clock clock, RuntimeMaintenance maintenance, LocalSessionAssets assets, Consumer<String> completeRun,
            FullTaskJournal journal, FullWriteDispatch fullWrites) {
        this.server = server;
        this.guard = guard;
        this.sessions = sessions;
        this.code = code;
        this.modelId = modelId;
        this.modelDigest = modelDigest;
        this.agentTasksEnabled = agentTasksEnabled;
        this.model = model;
        this.runtime = runtime;
        this.planMode = planMode;
        this.clock = clock;
        this.maintenance = maintenance;
        this.assets = assets;
        this.completeRun = completeRun;
        this.fullTasks = journal == null ? null : new FullTaskScheduler(journal, workers);
        this.fullWrites = fullWrites;
        server.setExecutor(workers);
        server.createContext("/v1/", this::handle);
    }

    void start() {
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                String user = guard.userKey(exchange.getRemoteAddress().getAddress(), exchange.getRequestHeaders());
                route(exchange, user);
            } catch (RequestRejected expected) {
                send(exchange, expected.status(), expected.code(), expected.getMessage(), null);
            } catch (InstallRejected rejected) {
                int status = rejected.code().startsWith("TOOL_GRANT_") ? 403 : 409;
                send(exchange, status, rejected.code(), rejected.getMessage(), null);
            } catch (SQLException broken) {
                send(exchange, 503, "STATE_UNAVAILABLE", "Local session state is unavailable", null);
            }
        }
    }

    private void route(HttpExchange exchange, String user) throws IOException, SQLException {
        String path = exchange.getRequestURI().getRawPath();
        String operation = exchange.getRequestMethod();
        if (path.equals("/v1/apps/" + code + "/tasks") || path.equals("/v1/tasks")
                || path.startsWith("/v1/tasks/")) {
            taskRoute(exchange, user, path, operation);
            return;
        }
        if ("GET".equals(operation) && path.matches("/v1/runs/r_[a-f0-9]{32}")) {
            String run = path.substring("/v1/runs/".length());
            var record = sessions.run(run, user).get("run");
            if (assets != null && guard.protectedChannel()) {
                var documents = assets.documentArtifacts(user, run);
                if (!documents.isEmpty()) ((ObjectNode) record).set("artifacts", JSON.valueToTree(documents));
            }
            success(exchange, record);
            return;
        }
        if (assets != null && "GET".equals(operation)
                && path.matches("/v1/runs/r_[a-f0-9]{32}/artifacts/[A-Za-z0-9_-]{1,80}/download")) {
            var values = path.split("/");
            download(exchange, user, values[3], values[5]);
            return;
        }
        if (runtime != null && path.matches("/v1/runs/r_[a-f0-9]{32}/plan(?:/confirm)?")) {
            planRoute(exchange, user, path, operation);
            return;
        }
        String base = "/v1/apps/" + code + "/sessions";
        if (path.equals(base)) {
            if ("POST".equals(operation)) {
                var request = body(exchange, true);
                if (!request.isEmpty()) {
                    throw new RequestRejected(400, "SESSION_REQUEST_INVALID", "The session uses the installed release");
                }
                String created;
                try (var admitted = admit()) {
                    created = sessions.create(user);
                }
                success(exchange, sessions.get(created, user));
                return;
            }
            if ("GET".equals(operation)) {
                var query = query(exchange);
                if (!"true".equals(query.get("mine"))) {
                    throw new RequestRejected(400, "SESSION_SCOPE_INVALID", "List sessions with mine=true");
                }
                int limit = limit(query.get("limit"), 50, 200);
                long before = parseTime(query.get("before"));
                var listed = sessions.list(user, before, limit + 1);
                var result = JSON.createObjectNode();
                result.set("sessions", JSON.valueToTree(listed.stream().limit(limit).toList()));
                if (listed.size() > limit) {
                    result.put("nextBefore", listed.get(limit - 1).get("lastActiveAt").toString());
                }
                success(exchange, result);
                return;
            }
            throw notFound();
        }
        if (!path.startsWith(base + "/")) throw notFound();
        String tail = path.substring(base.length() + 1);
        String[] segments = tail.split("/", -1);
        String id = segments[0];
        if (!id.matches("s_[a-f0-9]{32}")) throw notFound();
        String leaf = segments.length == 1 ? "" : tail.substring(id.length() + 1);
        if ("GET".equals(operation)) {
            switch (leaf) {
                case "" -> success(exchange, sessions.get(id, user));
                case "events" -> eventPage(exchange, id, user);
                case "events/stream" -> stream(exchange, (after, limit) -> sessions.events(id, user, after, limit));
                case "memory/search" -> {
                    if (assets == null) throw notFound();
                    var query = query(exchange);
                    if (!Set.of("query", "limit").containsAll(query.keySet())) throw invalidRequest();
                    success(exchange, assets.retrieve(user, id, null, query.get("query"), limit(query.get("limit"), 5, 20)));
                }
                default -> throw notFound();
            }
        } else if ("POST".equals(operation) && leaf.equals("turns")) {
            submit(exchange, id, user);
        } else if ("POST".equals(operation) && leaf.equals("artifacts") && assets != null && assets.documentUploads()) {
            uploadDocument(exchange, id, user);
        } else {
            throw notFound();
        }
    }

    private void uploadDocument(HttpExchange exchange, String session, String user) throws IOException, SQLException {
        if (!guard.protectedChannel()) throw notFound();
        var documents = assets.documents();
        documents.requireUploadSession(user, session);
        var contentType = exchange.getRequestHeaders().get("Content-Type");
        if (contentType == null || contentType.size() != 1
                || !cn.agentplatform.bundle.PortableDocumentTool.MIME.equals(contentType.getFirst())
                || exchange.getRequestHeaders().containsKey("Content-Encoding")) {
            throw new RequestRejected(415, "ARTIFACT_FORMAT_UNSUPPORTED", "Upload a raw DOCX document");
        }
        if (!documentUploads.tryAcquire()) {
            throw new RequestRejected(429, "ARTIFACT_UPLOAD_BUSY", "The document upload limit has been reached");
        }
        try {
            int limit = cn.agentplatform.bundle.PortableDocumentTool.MAX_FILE_BYTES;
            byte[] bytes = exchange.getRequestBody().readNBytes(limit + 1);
            LocalDocumentAssets.requireDocumentBytes(bytes);
            LocalSessionAssets.ArtifactInfo uploaded;
            try (var admitted = admit()) {
                uploaded = documents.upload(user, session, bytes);
            }
            success(exchange, JSON.valueToTree(uploaded));
        } finally {
            documentUploads.release();
        }
    }

    private void taskRoute(HttpExchange exchange, String user, String path, String method) throws IOException, SQLException {
        if (path.equals("/v1/apps/" + code + "/tasks") || path.equals("/v1/tasks")) {
            if ("GET".equals(method)) {
                var query = query(exchange);
                if (!Set.of("appCode", "state", "page", "pageSize").containsAll(query.keySet())) throw invalidRequest();
                if (query.containsKey("appCode") && !code.equals(query.get("appCode"))) throw notFound();
                String state = query.get("state");
                if (state != null && !state.matches("[A-Z_]{1,40}")) throw invalidRequest();
                success(exchange, sessions.listTasks(user, state, limit(query.get("page"), 1, 1_000_000),
                        limit(query.get("pageSize"), 20, 100)));
                return;
            }
            if ("POST".equals(method) && !path.equals("/v1/tasks")) {
                submitTask(exchange, user);
                return;
            }
            throw notFound();
        }
        if (!"GET".equals(method)) throw notFound();
        String tail = path.substring("/v1/tasks/".length());
        int slash = tail.indexOf('/');
        String id = slash < 0 ? tail : tail.substring(0, slash);
        if (!id.matches("task-[a-f0-9]{20}")) throw notFound();
        switch (slash < 0 ? "" : tail.substring(slash + 1)) {
            case "" -> success(exchange, sessions.taskView(sessions.task(id, user)));
            case "result" -> {
                var result = sessions.taskResult(id, user);
                if (assets != null && "SUCCEEDED".equals(result.get("state"))) {
                    result.put("artifacts", assets.artifacts(user, sessions.task(id, user).turn().runId(), guard.protectedChannel()));
                }
                success(exchange, result);
            }
            case "events" -> {
                var query = query(exchange);
                long after = cursor(query.get("afterSeq"));
                int limit = limit(query.get("limit"), 200, 1000);
                eventPage(exchange, "taskId", id, after, limit, sessions.taskEvents(id, user, after, limit + 1));
            }
            case "events/stream" -> stream(exchange, (after, limit) -> sessions.taskEvents(id, user, after, limit));
            default -> throw notFound();
        }
    }

    private void download(HttpExchange exchange, String user, String run, String id) throws IOException, SQLException {
        if (id.matches("art_[a-f0-9]{32}") && !guard.protectedChannel()) throw notFound();
        var attachment = assets.download(user, run, id);
        var info = attachment.info();
        var content = attachment.content();
        exchange.getResponseHeaders().set("Content-Type", info.mediaType());
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + attachment.fileName() + "\"");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("ETag", "\"" + info.digest() + "\"");
        exchange.sendResponseHeaders(200, content.length);
        exchange.getResponseBody().write(content);
    }

    private void submitTask(HttpExchange exchange, String user) throws IOException, SQLException {
        var request = body(exchange, false);
        String mode = request.path("mode").asText("");
        if (!Set.of("AGENT", "PLAN").contains(mode)) {
            throw new RequestRejected(400, "TASK_REQUEST_INVALID", "Specify an explicit task mode");
        }
        if (!agentTasksEnabled || mode.equals("PLAN") && planMode.equals("off")) {
            throw new RequestRejected(409, "TASK_PLAN_UNAVAILABLE", "The task requires the planning runtime");
        }
        boolean flow = runtime != null && runtime.isFlow();
        if (flow && !"TASK".equals(runtime.trigger())) {
            throw new RequestRejected(409, "FLOW_TRIGGER_MISMATCH", "The signed flow is configured for conversation turns");
        }
        var tools = request.path("toolPolicy");
        if (!tools.isMissingNode() && (!tools.isObject() || tools.size() != 1
                || !tools.path("allowedToolRefs").isArray() || !tools.path("allowedToolRefs").isEmpty())) {
            throw new RequestRejected(403, "HOST_ACCESS_DENIED", "Task requests cannot grant tool access");
        }
        String requestId = request.path("requestId").textValue();
        String goal = request.path("goal").textValue();
        var inputs = request.path("inputs");
        if (requestId == null || requestId.isBlank() || requestId.length() > 48 || goal == null || goal.isBlank()
                || !Set.of("mode", "requestId", "goal", "inputs", "toolPolicy").containsAll(
                        request.properties().stream().map(Map.Entry::getKey).toList())
                || (!inputs.isMissingNode() && !inputs.isObject())
                || (!flow && !inputs.isEmpty() && (inputs.size() != 1 || !inputs.path("message").isTextual()
                   || inputs.path("message").textValue().isBlank()))) {
            throw new RequestRejected(400, "TASK_REQUEST_INVALID", "A task needs a request ID and goal");
        }
        String message = flow ? (inputs.isMissingNode() ? "{}" : inputs.toString())
                : (inputs.isEmpty() ? goal : inputs.path("message").textValue());
        var grant = grant(exchange, user, requestId);
        SessionState.Task task;
        try (var admitted = admit()) {
            task = sessions.submitTask(user, requestId, goal, message, modelId, modelDigest, mode);
            if (fullTasks == null) {
                schedule(task.sessionId(), user, task.turn(), grant, mode.equals("PLAN"), null);
            } else {
                scheduleFullSubmission(task, user, requestId, grant);
            }
        }
        success(exchange, sessions.taskView(task));
    }

    private void submit(HttpExchange exchange, String session, String user) throws IOException, SQLException {
        if (runtime != null && runtime.isFlow() && !"CHAT".equals(runtime.trigger())) {
            throw new RequestRejected(409, "FLOW_TRIGGER_MISMATCH", "The signed flow is configured for tasks");
        }
        var request = body(exchange, false);
        var inputs = request.path("inputs");
        String requestId = request.path("requestId").asText("");
        String message = inputs.path("message").asText("");
        if (!request.path("requestId").isTextual() || requestId.isBlank() || requestId.length() > 48
                || !inputs.isObject() || !inputs.path("message").isTextual() || message.isBlank()
                || !inputs.properties().stream().allMatch(field -> field.getKey().equals("message"))
                || !request.properties().stream().allMatch(field -> Set.of("requestId", "inputs").contains(field.getKey()))) {
            throw new RequestRejected(400, "TURN_REQUEST_INVALID", "A turn needs a request ID and message");
        }
        var grant = grant(exchange, user, requestId);
        SessionState.Turn turn;
        try (var admitted = admit()) {
            turn = sessions.submit(session, user, requestId, message, modelId, modelDigest);
            schedule(session, user, turn, grant, false, null);
        }
        success(exchange, Map.of("sessionId", session, "runId", turn.runId(), "turnNo", turn.turnNo(),
                "status", turn.status()));
    }

    private void planRoute(HttpExchange exchange, String user, String path, String method) throws IOException, SQLException {
        String run = path.substring("/v1/runs/".length(), path.indexOf("/plan"));
        var current = sessions.plan(run, user);
        if ("GET".equals(method) && path.endsWith("/plan")) {
            success(exchange, planView(current));
            return;
        }
        if (!"POST".equals(method) || !path.endsWith("/confirm")) throw notFound();
        var request = body(exchange, false);
        var digest = request.path("planDigest");
        var approve = request.path("approve");
        if (request.size() != 2 || !digest.isTextual() || !digest.textValue().matches("sha256:[a-f0-9]{64}")
                || !approve.isBoolean()) throw invalidRequest();
        if (!current.digest().equals(digest.textValue())) {
            throw new RequestRejected(409, "PLAN_DIGEST_MISMATCH", "The decision must match the reviewed plan");
        }
        if (!current.releaseId().equals(sessions.releaseId())) {
            throw new RequestRejected(409, "PLAN_RELEASE_MISMATCH", "Only the active release can accept new plan decisions");
        }
        var grant = grant(exchange, user, current.requestId());
        if (approve.booleanValue() && "PENDING".equals(current.state()) && current.expiresAt() > clock.millis()) {
            runtime.validateApproval(context(current.sessionId(), user, current.turn(), grant), current.proposal());
        }
        SessionState.RunPlan decided;
        try (var admitted = admit()) {
            decided = sessions.decidePlan(run, user, digest.textValue(), approve.booleanValue(), false);
            if (approve.booleanValue() && "APPROVED".equals(decided.state())) {
                scheduleApproved(user, grant, decided);
            }
        }
        if (Set.of("DENIED", "EXPIRED").contains(decided.state())) completeRun.accept(run);
        if ("EXPIRED".equals(decided.state())) {
            throw new RequestRejected(409, "PLAN_EXPIRED", "The plan decision has expired");
        }
        success(exchange, planView(decided));
    }

    private static Map<String, Object> planView(SessionState.RunPlan plan) {
        return Map.of("runId", plan.turn().runId(), "requestId", plan.requestId(), "releaseId", plan.releaseId(),
                "planDigest", plan.digest(), "state", plan.state(),
                "expiresAt", Instant.ofEpochMilli(plan.expiresAt()).toString(), "proposal", plan.proposal());
    }

    private ScopedToolGrant grant(HttpExchange exchange, String user, String requestId) {
        return ScopedToolGrant.read(exchange.getRequestHeaders(), guard.protectedChannel(),
                new ScopedToolGrant.Scope(sessions.releaseId(), user, requestId, exchange.getRequestURI().getRawPath()),
                runtime == null ? Set.of() : runtime.toolCodes(), clock);
    }

    private Closeable admit() {
        if (maintenance == null) return () -> {};
        return maintenance.admit()::close;
    }

    private RuntimeExecution.Context context(String session, String user, SessionState.Turn turn, ScopedToolGrant grant) {
        return new RuntimeExecution.Context(sessions.releaseId(), user, session, turn.runId(), turn.turnNo(), grant);
    }

    private void schedule(String session, String user, SessionState.Turn turn, ScopedToolGrant grant,
                          boolean planOnly, SessionState.RunPlan approved) throws SQLException {
        if (turn.fresh()) {
            try {
                workers.submit(() -> execute(session, user, turn, grant, planOnly, approved, null));
            } catch (RejectedExecutionException stopping) {
                sessions.finish(session, user, turn, "", "RUNTIME_STOPPING");
                completeRun.accept(turn.runId());
                throw new RequestRejected(503, "RUNTIME_STOPPING", "The runtime is stopping");
            }
        }
    }

    private void scheduleFullSubmission(SessionState.Task task, String user, String requestId, ScopedToolGrant grant)
            throws SQLException {
        if ("SUCCEEDED".equals(task.turn().status()) || "FAILED".equals(task.turn().status())) return;
        SessionState.RunPlan plan = null;
        try {
            plan = sessions.plan(task.turn().runId(), user);
        } catch (RequestRejected missing) {
            if (missing.status() != 404) throw missing;
        }
        boolean planOnly = "PLAN".equals(task.mode());
        if (plan != null && !"APPROVED".equals(plan.state())
                && !("PENDING".equals(plan.state()) && "auto".equals(planMode) && !planOnly)) return;
        var scope = new FullTaskJournal.TaskScope(sessions.releaseId(), user, requestId);
        scheduleFull(scope, task.sessionId(), task.turn(), grant, planOnly, plan);
    }

    private void scheduleApproved(String user, ScopedToolGrant grant, SessionState.RunPlan decided) throws SQLException {
        if (fullTasks != null) {
            var scope = new FullTaskJournal.TaskScope(sessions.releaseId(), user, decided.requestId());
            if (fullTasks.owns(scope, decided.turn().runId())) {
                scheduleFull(scope, decided.sessionId(), decided.turn(), grant, false, decided);
                return;
            }
        }
        schedule(decided.sessionId(), user, decided.turn(), grant, false, decided);
    }

    private void scheduleFull(FullTaskJournal.TaskScope scope, String session, SessionState.Turn turn, ScopedToolGrant grant,
            boolean planOnly, SessionState.RunPlan approved) throws SQLException {
        fullTasks.dispatch(scope, turn.runId(), () -> {
            if (!grant.tools().isEmpty() && !grant.expiresAt().isAfter(clock.instant())) {
                throw new InstallRejected("TOOL_GRANT_EXPIRED", "The host tool authorization has expired");
            }
            if (approved != null) runtime.validateApproval(context(session, scope.userKey(), turn, grant), approved.proposal());
        }, lease -> execute(session, scope.userKey(), turn, grant, planOnly, approved, lease));
    }

    private void execute(String session, String user, SessionState.Turn turn, ScopedToolGrant grant,
                         boolean planOnly, SessionState.RunPlan approved, FullTaskJournal.Lease lease) {
        String text = "";
        String failure = null;
        try {
            var history = sessions.history(session, user);
            if (runtime == null) {
                text = model.respond(history);
            } else {
                var context = lease == null ? context(session, user, turn, grant)
                        : new RuntimeExecution.Context(sessions.releaseId(), user, session, turn.runId(), turn.turnNo(), grant,
                                new FullExecutionCheckpoints(fullTasks.journal(), lease, turn.runId(), modelDigest, fullWrites));
                if (approved != null && "APPROVED".equals(approved.state())) {
                    text = runtime.executePlan(context, history, approved.proposal());
                } else if ("off".equals(planMode)) {
                    text = runtime.direct(context, history);
                } else {
                    boolean waitForDecision = planOnly || "confirm".equals(planMode);
                    var review = approved == null ? sessions.propose(session, user, turn, runtime.propose(context, history),
                            lease, waitForDecision) : approved;
                    if (waitForDecision) return;
                    SessionState.RunPlan decided;
                    try (var admitted = admit()) {
                        decided = sessions.decidePlan(turn.runId(), user, review.digest(), true, true, lease);
                    }
                    if ("EXPIRED".equals(decided.state())) {
                        if (lease != null) fullTasks.journal().fail(lease, "PLAN_EXPIRED");
                        completeRun.accept(turn.runId());
                        return;
                    }
                    if (!decided.turn().fresh()) return;
                    text = runtime.executePlan(context, history, decided.proposal());
                }
            }
        } catch (InstallRejected failureCode) {
            failure = failureCode.code();
        } catch (RequestRejected failureCode) {
            failure = failureCode.code();
        } catch (IOException | SQLException | RuntimeException failed) {
            failure = "TURN_FAILED";
        }
        try {
            if (lease == null) {
                sessions.finish(session, user, turn, text, failure);
            } else if (Thread.currentThread().isInterrupted() || "FULL_TASK_LEASE_LOST".equals(failure)
                    || "FULL_CHECKPOINT_UNAVAILABLE".equals(failure)) {
                // The next owner will resume from the durable result of the last completed step.
                return;
            } else if ("TOOL_GRANT_EXPIRED".equals(failure)) {
                fullTasks.journal().awaitAuthorization(lease);
                return;
            } else {
                if (!sessions.finishFullTask(lease, text, failure)) return;
            }
            completeRun.accept(turn.runId());
        } catch (SQLException | RequestRejected | InstallRejected unavailable) {
            System.err.println("{\"event\":\"turn_result_commit_failed\"}");
        }
    }

    private void eventPage(HttpExchange exchange, String id, String user) throws IOException, SQLException {
        var query = query(exchange);
        String surface = query.get("surfaceOnly");
        if (surface != null && !Set.of("true", "false").contains(surface)) throw invalidRequest();
        if ("false".equals(surface)) {
            throw new RequestRejected(403, "HOST_ACCESS_DENIED", "Use the local diagnostics command for private evidence");
        }
        long after = cursor(query.get("afterSeq"));
        int limit = limit(query.get("limit"), 200, 1000);
        eventPage(exchange, "sessionId", id, after, limit, sessions.events(id, user, after, limit + 1));
    }

    private static void eventPage(HttpExchange exchange, String resource, String id, long after, int limit,
                                  List<SessionState.Event> events) throws IOException {
        boolean truncated = events.size() > limit;
        var page = events.stream().limit(limit).toList();
        success(exchange, Map.of(resource, id, "events", page,
                "nextAfterSeq", page.isEmpty() ? after : page.getLast().seq(), "truncated", truncated));
    }

    private void stream(HttpExchange exchange, EventSource source) throws IOException, SQLException {
        var sources = exchange.getRequestHeaders().get("Last-Event-ID");
        if (sources != null && sources.size() != 1) throw invalidRequest();
        String header = sources == null ? null : sources.getFirst();
        String fallback = query(exchange).get("Last-Event-ID");
        if (header != null && fallback != null && cursor(header) != cursor(fallback)) throw invalidRequest();
        long seq = cursor(header == null ? fallback : header);
        var pending = source.read(seq, SSE_PAGE);
        if (!streams.tryAcquire()) throw new RequestRejected(429, "STREAM_LIMIT_REACHED", "Too many open event streams");
        try {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
                long last = System.nanoTime();
                while (!Thread.currentThread().isInterrupted()) {
                    for (var event : pending) {
                        String frame = "id: " + event.seq() + "\nevent: " + event.type() + "\ndata: "
                                + JSON.writeValueAsString(event.data()) + "\n\n";
                        output.write(frame.getBytes(StandardCharsets.UTF_8));
                        seq = event.seq();
                    }
                    if (!pending.isEmpty()) {
                        output.flush();
                        last = System.nanoTime();
                    } else if (System.nanoTime() - last >= SSE_HEARTBEAT_NANOS) {
                        output.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                        output.flush();
                        last = System.nanoTime();
                    }
                    Thread.sleep(200);
                    pending = source.read(seq, SSE_PAGE);
                }
            } catch (IOException | SQLException | RequestRejected disconnected) {
                // The client can reconnect with the last received event ID.
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
            }
        } finally {
            streams.release();
        }
    }

    private static JsonNode body(HttpExchange exchange, boolean optional) throws IOException {
        try (var incoming = exchange.getRequestBody()) {
            byte[] bytes = incoming.readNBytes(MAX_REQUEST_BYTES + 1);
            if (optional && bytes.length == 0) return JSON.createObjectNode();
            if (bytes.length > MAX_REQUEST_BYTES) throw new RequestRejected(413, "REQUEST_TOO_LARGE", "Request body exceeds the runtime limit");
            try {
                var parsed = JSON.readTree(bytes);
                if (parsed == null || !parsed.isObject()) throw invalidRequest();
                return parsed;
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw invalidRequest();
            }
        }
    }

    private static long cursor(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        if (!raw.matches("[0-9]{1,19}")) throw invalidRequest();
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException invalid) {
            throw invalidRequest();
        }
    }

    private static int limit(String requested, int fallback, int cap) {
        if (requested == null) return fallback;
        long parsed = cursor(requested);
        if (parsed == 0 || parsed > cap) throw invalidRequest();
        return (int) parsed;
    }

    private static long parseTime(String requested) {
        if (requested == null) return Long.MAX_VALUE;
        try {
            return Instant.parse(requested).toEpochMilli();
        } catch (java.time.DateTimeException | ArithmeticException invalid) {
            throw invalidRequest();
        }
    }

    private static Map<String, String> query(HttpExchange exchange) {
        var values = new HashMap<String, String>();
        var input = exchange.getRequestURI().getRawQuery();
        if (input == null) return values;
        try {
            for (String field : input.split("&")) {
                int equals = field.indexOf('=');
                if (equals < 1 || values.putIfAbsent(URLDecoder.decode(field.substring(0, equals), StandardCharsets.UTF_8),
                        URLDecoder.decode(field.substring(equals + 1), StandardCharsets.UTF_8)) != null) throw invalidRequest();
            }
        } catch (IllegalArgumentException malformed) {
            throw invalidRequest();
        }
        return values;
    }

    private static void success(HttpExchange exchange, Object value) throws IOException {
        send(exchange, 200, "OK", "ok", value);
    }

    private record Envelope(String code, String message, Object data, String traceId) {}

    private static void send(HttpExchange exchange, int status, String code, String message, Object value)
            throws IOException {
        byte[] response = JSON.writeValueAsBytes(new Envelope(code, message, value, java.util.UUID.randomUUID().toString()));
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
    }

    private static RequestRejected invalidRequest() {
        return new RequestRejected(400, "INVALID_INPUT", "Invalid request parameters");
    }

    private static RequestRejected notFound() {
        return new RequestRejected(404, "RESOURCE_NOT_FOUND", "Runtime route not found");
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
        if (fullTasks != null) fullTasks.close();
        boolean interrupted = false;
        while (!workers.isTerminated()) {
            try {
                workers.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException stopping) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
