package cn.agentplatform.standalone;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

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
        this.server = server;
        this.guard = guard;
        this.sessions = sessions;
        this.code = code;
        this.modelId = modelId;
        this.modelDigest = modelDigest;
        this.agentTasksEnabled = agentTasksEnabled;
        this.model = model;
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
            success(exchange, sessions.run(path.substring("/v1/runs/".length()), user).get("run"));
            return;
        }
        String base = "/v1/apps/" + code + "/sessions";
        if (path.equals(base)) {
            if ("POST".equals(operation)) {
                var request = body(exchange, true);
                if (!request.isEmpty()) {
                    throw new RequestRejected(400, "SESSION_REQUEST_INVALID", "The session uses the installed release");
                }
                success(exchange, sessions.get(sessions.create(user), user));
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
                default -> throw notFound();
            }
        } else if ("POST".equals(operation) && leaf.equals("turns")) {
            submit(exchange, id, user);
        } else {
            throw notFound();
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
            case "result" -> success(exchange, sessions.taskResult(id, user));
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

    private void submitTask(HttpExchange exchange, String user) throws IOException, SQLException {
        var request = body(exchange, false);
        String mode = request.path("mode").asText("");
        if (!Set.of("AGENT", "PLAN").contains(mode)) {
            throw new RequestRejected(400, "TASK_REQUEST_INVALID", "Specify an explicit task mode");
        }
        if (!agentTasksEnabled || mode.equals("PLAN")) {
            throw new RequestRejected(409, "TASK_PLAN_UNAVAILABLE", "The task requires the planning runtime");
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
                || (!inputs.isEmpty() && (inputs.size() != 1 || !inputs.path("message").isTextual()
                   || inputs.path("message").textValue().isBlank()))) {
            throw new RequestRejected(400, "TASK_REQUEST_INVALID", "A task needs a request ID and goal");
        }
        String message = inputs.isEmpty() ? goal : inputs.path("message").textValue();
        var task = sessions.submitTask(user, requestId, goal, message, modelId, modelDigest);
        schedule(task.sessionId(), user, task.turn());
        success(exchange, sessions.taskView(task));
    }

    private void submit(HttpExchange exchange, String session, String user) throws IOException, SQLException {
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
        var turn = sessions.submit(session, user, requestId, message, modelId, modelDigest);
        schedule(session, user, turn);
        success(exchange, Map.of("sessionId", session, "runId", turn.runId(), "turnNo", turn.turnNo(),
                "status", turn.status()));
    }

    private void schedule(String session, String user, SessionState.Turn turn) throws SQLException {
        if (turn.fresh()) {
            try {
                workers.submit(() -> execute(session, user, turn));
            } catch (RejectedExecutionException stopping) {
                sessions.finish(session, user, turn, "", "RUNTIME_STOPPING");
                throw new RequestRejected(503, "RUNTIME_STOPPING", "The runtime is stopping");
            }
        }
    }

    private void execute(String session, String user, SessionState.Turn turn) {
        String text = "";
        String failure = null;
        try {
            text = model.respond(sessions.history(session, user));
        } catch (InstallRejected failureCode) {
            failure = failureCode.code();
        } catch (SQLException | RuntimeException failed) {
            failure = "TURN_FAILED";
        }
        try {
            sessions.finish(session, user, turn, text, failure);
        } catch (SQLException | RequestRejected unavailable) {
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
    }
}
