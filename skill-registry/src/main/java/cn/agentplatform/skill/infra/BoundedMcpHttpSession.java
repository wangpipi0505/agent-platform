package cn.agentplatform.skill.infra;

import static cn.agentplatform.skill.infra.BoundedMcpSseTransport.*;
import static cn.agentplatform.skill.infra.McpTransport.Categories.*;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.SecretVault;
import cn.agentplatform.common.schema.SchemaDeadline;
import cn.agentplatform.skill.domain.SkillRules;
import cn.agentplatform.skill.infra.McpTransport.McpTransportFailure;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** One explicitly selected Streamable HTTP session and one shared deadline for all RPCs. */
final class BoundedMcpHttpSession implements AutoCloseable {
    private static final String PRIMARY_VERSION = "2025-06-18";
    private static final String COMPATIBLE_VERSION = "2025-03-26";
    private static final String SESSION = "Mcp-Session-Id";
    private static final String VERSION = "Mcp-Protocol-Version";
    private static final String JSON = "application/json";
    private static final String SSE = "text/event-stream";
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private static final ObjectMapper MAPPER = Json.mapper().copy()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static {
        MAPPER.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxDocumentLength(EVENT_BYTES).maxStringLength(EVENT_BYTES).maxNameLength(1024)
                .maxNestingDepth(64).maxTokenCount(100000).maxNumberLength(1000).build());
    }

    private final Map<String, Object> contract;
    private final URI endpoint;
    private final String authorization;
    private final long deadline;
    private volatile String sessionId;
    private String version;
    private long rpcId;
    private int totalBytes;
    private int events;
    private volatile boolean callSent;

    BoundedMcpHttpSession(Map<String, Object> contract, long deadline) {
        this.contract = contract;
        this.deadline = deadline;
        try {
            endpoint = SkillRules.endpoint(Objects.toString(contract.get("endpoint"), ""));
        } catch (IllegalArgumentException invalid) {
            throw protocol("MCP 端点地址无效");
        }
        String ref = Objects.toString(contract.get("authRef"), "");
        try {
            authorization = ref.isBlank() ? null : "Bearer " + SecretVault.resolve(ref);
        } catch (RuntimeException invalid) {
            throw new McpTransportFailure(AUTH_FAILED, "MCP 凭据引用不可用");
        }
    }

    JsonNode initialize() {
        var initialized = rpc("initialize", Map.of("protocolVersion", PRIMARY_VERSION,
                "capabilities", Map.of(), "clientInfo", Map.of("name", "agent-platform", "version", "1")));
        var negotiated = initialized.path("protocolVersion").asText();
        var server = initialized.path("serverInfo");
        if (!Set.of(PRIMARY_VERSION, COMPATIBLE_VERSION).contains(negotiated)
                || !validServerInfo(server.path("name")) || !validServerInfo(server.path("version"))
                || !initialized.path("capabilities").path("tools").isObject())
            throw protocol("MCP 协议协商失败或服务端未声明工具能力");
        version = negotiated;
        exchange("notifications/initialized", Map.of("jsonrpc", "2.0", "method", "notifications/initialized"), 0);
        return Json.tree(Map.of("protocolVersion", version,
                "serverInfo", Map.of("name", server.path("name"), "version", server.path("version")),
                "capabilities", Map.of("tools", Map.of())));
    }

    private static boolean validServerInfo(JsonNode value) {
        return value.isTextual() && !value.textValue().isBlank() && value.textValue().length() <= 256;
    }

    JsonNode call(String tool, Map<String, Object> arguments) {
        return rpc("tools/call", Map.of("name", tool, "arguments", arguments));
    }

    boolean callSent() {
        return callSent;
    }

    List<Map<String, Object>> tools() {
        var tools = new ArrayList<Map<String, Object>>();
        var names = new HashSet<String>();
        var cursors = new HashSet<String>();
        String cursor = null;
        int catalogBytes = 0;
        for (int page = 0; page < 16; page++) {
            var result = rpc("tools/list", cursor == null ? Map.of() : Map.of("cursor", cursor));
            var list = result.path("tools");
            if (!list.isArray() || list.size() + tools.size() > 100) throw protocol("MCP 工具列表无效或超过 100 项");
            for (var tool : list) {
                SchemaDeadline.check();
                String name = tool.path("name").asText();
                String description = tool.path("description").asText("");
                if (!name.matches("[A-Za-z0-9_.-]{1,128}") || !names.add(name) || description.length() > 2048)
                    throw protocol("MCP 工具名称或描述无效");
                var input = tool.path("inputSchema");
                var output = tool.path("outputSchema");
                catalogBytes += checkSchema(input) + name.length() + description.length() * 3;
                if (!output.isMissingNode()) catalogBytes += checkSchema(output);
                if (catalogBytes > CATALOG_BYTES) throw protocol("MCP 工具目录超过接收上限");
                var row = new LinkedHashMap<String, Object>();
                row.put("name", name);
                row.put("description", description);
                row.put("inputSchema", MAPPER.convertValue(input, Map.class));
                if (!output.isMissingNode()) row.put("outputSchema", MAPPER.convertValue(output, Map.class));
                tools.add(row);
            }
            var next = result.path("nextCursor");
            if (next.isMissingNode() || next.isNull()) return tools;
            if (!next.isTextual() || next.textValue().isBlank() || next.textValue().length() > 1024
                    || !cursors.add(next.textValue())) throw protocol("MCP 工具分页游标无效或循环");
            cursor = next.textValue();
        }
        throw protocol("MCP 工具分页超过 16 页");
    }

    private static int checkSchema(JsonNode schema) {
        int bytes = Json.write(schema).getBytes(StandardCharsets.UTF_8).length;
        if (!schema.isObject() || !"object".equals(schema.path("type").asText()) || bytes > SCHEMA_BYTES)
            throw protocol("MCP 工具 Schema 必须为有界 object");
        try {
            SkillRules.mcpSchema(MAPPER.convertValue(schema, Map.class));
        } catch (RuntimeException invalid) {
            throw protocol("MCP 工具 Schema 无法校验");
        }
        return bytes;
    }

    private JsonNode rpc(String method, Map<String, Object> parameters) {
        long id = ++rpcId;
        return exchange(method, Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", parameters), id);
    }

    private JsonNode exchange(String method, Map<String, Object> message, long id) {
        byte[] body = boundedRequest(message);
        var request = request("POST", remaining()).header("Content-Type", JSON).POST(once(body)).build();
        return run(() -> {
            if ("tools/call".equals(method)) callSent = true;
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = new BufferedInputStream(response.body())) {
                int status = response.statusCode();
                if (status == 401 || status == 403) throw new McpTransportFailure(AUTH_FAILED, "MCP 端点拒绝凭据");
                if (status >= 500 && status <= 599) throw new McpTransportFailure(UNREACHABLE, "MCP 端点暂不可用");
                if (id == 0) {
                    if (status == 202 && stream.read() < 0) return null;
                    throw protocol("MCP 通知未被接受");
                }
                if (status != 200) throw protocol("MCP 端点拒绝协议请求");
                if ("initialize".equals(method)) {
                    var ids = response.headers().allValues(SESSION);
                    if (!ids.isEmpty()) {
                        if (ids.size() != 1 || !ids.getFirst().matches("[\\x21-\\x7e]{1,1024}"))
                            throw protocol("MCP 会话标识无效");
                        sessionId = ids.getFirst();
                    }
                }
                String type = response.headers().firstValue("Content-Type").orElse("")
                        .split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                return switch (type) {
                    case JSON -> {
                        var result = response(parse(readJson(stream)), id);
                        if (result == null) throw protocol("MCP JSON 无匹配响应");
                        yield result;
                    }
                    case SSE -> readEvents(stream, id);
                    default -> throw protocol("MCP 响应媒体类型无效");
                };
            }
        }, remaining());
    }

    private HttpRequest.Builder request(String method, Duration timeout) {
        ApprovedConnectionExecution.check(contract, endpoint.toString(), method);
        var request = HttpRequest.newBuilder(endpoint).timeout(timeout).header("Accept", JSON + ", " + SSE);
        if (authorization != null) request.header("Authorization", authorization);
        if (version != null) request.header(VERSION, version);
        if (sessionId != null) request.header(SESSION, sessionId);
        return request;
    }

    private Duration remaining() {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new McpTransportFailure(TIMEOUT, "MCP 会话总时限已到");
        return Duration.ofNanos(nanos);
    }

    private JsonNode readEvents(InputStream stream, long id) throws IOException {
        var line = new ByteArrayOutputStream();
        var event = new ByteArrayOutputStream();
        boolean afterCR = false;
        boolean first = true;
        for (int value; (value = countedRead(stream)) >= 0;) {
            if (value == '\n' && afterCR) { afterCR = false; continue; }
            afterCR = value == '\r';
            if (!afterCR && value != '\n') {
                if (line.size() == EVENT_BYTES) throw protocol("MCP SSE 行超过上限");
                line.write(value);
                continue;
            }
            String field;
            try {
                field = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(line.toByteArray())).toString();
            } catch (CharacterCodingException invalid) {
                throw protocol("MCP SSE 响应不是 UTF-8");
            }
            line.reset();
            if (first && field.startsWith("\ufeff")) field = field.substring(1);
            first = false;
            if (field.isEmpty() && event.size() > 0) {
                if (++events > MAX_EVENTS) throw protocol("MCP SSE 事件数量超过上限");
                var result = response(parse(event.toByteArray()), id);
                if (result != null) return result;
                event.reset();
            } else if (field.equals("data") || field.startsWith("data:")) {
                String data = field.length() <= 5 ? "" : field.charAt(5) == ' ' ? field.substring(6) : field.substring(5);
                byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
                if ((long) event.size() + bytes.length + 1 > EVENT_BYTES) throw protocol("MCP SSE 事件超过上限");
                event.writeBytes(bytes);
                event.write('\n');
            }
        }
        throw protocol("MCP SSE 连接在返回匹配响应前结束");
    }

    private byte[] readJson(InputStream stream) throws IOException {
        int limit = Math.min(EVENT_BYTES, TOTAL_BYTES - totalBytes);
        var data = stream.readNBytes(limit + 1);
        totalBytes += data.length;
        if (data.length > limit) throw protocol("MCP JSON 响应超过接收上限");
        return data;
    }

    private int countedRead(InputStream stream) throws IOException {
        int value = stream.read();
        if (value >= 0 && ++totalBytes > TOTAL_BYTES) throw protocol("MCP 会话响应超过接收上限");
        return value;
    }

    private static JsonNode parse(byte[] bytes) {
        try {
            return MAPPER.readTree(bytes);
        } catch (IOException invalid) {
            throw protocol("MCP JSON 响应无效");
        }
    }

    private JsonNode response(JsonNode message, long id) {
        if (message != null && message.isArray() && COMPATIBLE_VERSION.equals(version)) {
            for (var item : message) {
                var match = response(item, id);
                if (match != null) return match;
            }
            return null;
        }
        if (message == null || !message.isObject() || !"2.0".equals(message.path("jsonrpc").asText()))
            throw protocol("MCP JSON-RPC 消息无效");
        if (message.has("method")) {
            if (message.hasNonNull("id")) throw protocol("MCP 服务端请求未获客户端能力协商");
            return null;
        }
        if (!message.path("id").isIntegralNumber() || message.path("id").asLong() != id)
            throw protocol("MCP JSON-RPC 响应标识不匹配");
        if (!message.path("result").isObject() || message.has("error"))
            throw protocol("MCP JSON-RPC 请求失败");
        return message.path("result");
    }

    private static byte[] boundedRequest(Map<String, Object> message) {
        var bytes = new ByteArrayOutputStream();
        try {
            MAPPER.writeValue(new FilterOutputStream(bytes) {
                @Override public void write(int value) { check(1); bytes.write(value); }
                @Override public void write(byte[] values, int offset, int length) {
                    check(length);
                    bytes.write(values, offset, length);
                }
                private void check(int length) {
                    if ((long) bytes.size() + length > REQUEST_BYTES)
                        throw protocol("MCP 请求超过 128 KiB");
                }
            }, message);
        } catch (IOException invalid) {
            throw protocol("MCP 请求编码失败");
        }
        return bytes.toByteArray();
    }

    /** A second HTTP body subscription must never duplicate a business request. */
    private static HttpRequest.BodyPublisher once(byte[] body) {
        var subscribed = new AtomicBoolean();
        return new HttpRequest.BodyPublisher() {
            @Override public long contentLength() { return body.length; }
            @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                if (subscribed.compareAndSet(false, true)) {
                    HttpRequest.BodyPublishers.ofByteArray(body).subscribe(subscriber);
                    return;
                }
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override public void request(long n) {}
                    @Override public void cancel() {}
                });
                subscriber.onError(new IOException("MCP POST replay denied"));
            }
        };
    }

    private static JsonNode run(java.util.concurrent.Callable<JsonNode> action, Duration timeout) {
        var task = new FutureTask<>(action);
        Thread.ofVirtual().name("mcp-http-exchange").start(task);
        try {
            return task.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new McpTransportFailure(TIMEOUT, "MCP 请求中断");
        } catch (TimeoutException timeoutFailure) {
            throw new McpTransportFailure(TIMEOUT, "MCP 会话总时限已到");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof McpTransportFailure transportFailure) throw transportFailure;
            if (failed.getCause() instanceof HttpTimeoutException)
                throw new McpTransportFailure(TIMEOUT, "MCP 连接或响应超时");
            if (failed.getCause() instanceof IOException)
                throw new McpTransportFailure(UNREACHABLE, "MCP 连接或响应中断");
            throw protocol("MCP 请求无法完成");
        } finally {
            task.cancel(true);
        }
    }

    private static McpTransportFailure protocol(String text) {
        return new McpTransportFailure(PROTOCOL_ERROR, text);
    }

    @Override
    public void close() {
        if (sessionId == null || version == null) return;
        long nanos = Math.min(deadline - System.nanoTime(), Duration.ofMillis(200).toNanos());
        if (nanos <= 0) return;
        Duration timeout = Duration.ofNanos(nanos);
        try {
            var request = request("DELETE", timeout).DELETE().build();
            run(() -> {
                var reply = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
                reply.body().close();
                return null;
            }, timeout);
        } catch (RuntimeException ignored) {
            // Some servers do not support DELETE. Closing the local reply still releases the socket.
        }
    }
}
