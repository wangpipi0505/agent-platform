package cn.agentplatform.skill.infra;

import static cn.agentplatform.skill.application.SkillCatalog.*;

import cn.agentplatform.common.*;
import cn.agentplatform.common.schema.SchemaDeadline;
import cn.agentplatform.skill.domain.SkillRules;

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.spec.McpSchema;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Explicit MCP transport dispatch. Profiles are resolved by the skill execution boundary. */
public final class McpAdapter {
    // Both raw JSON and SDK records/text can coexist while decoding. Bound the whole
    // session before opening sockets, not only the final OutputGate byte array.
    static final Semaphore SESSIONS = new Semaphore(2, true);

    public Map<String, Object> discover(Map<String, Object> contract) {
        if (streamable(contract)) return streamableSession(contract, null, null, 0, null, 0);
        return session(contract, null, null, 0, null);
    }

    public SkillAdapters.Raw invoke(
            Map<String, Object> contract,
            Map<String, Object> arguments,
            long callId,
            String runId,
            long expectedAttempt,
            SkillAdapters gate) {
        SkillAdapters.requireAttempt(expectedAttempt);
        if (streamable(contract)) {
            try {
                return (SkillAdapters.Raw) streamableSession(contract, arguments, gate, callId, runId, expectedAttempt)
                        .get("result");
            } catch (McpTransport.McpTransportFailure failure) {
                String semantic = switch (failure.category()) {
                    case McpTransport.Categories.AUTH_FAILED -> "NO_PERMISSION";
                    case McpTransport.Categories.PROTOCOL_ERROR -> "OUTPUT_INVALID";
                    default -> "RETRYABLE_FAILURE";
                };
                throw new SkillAdapters.Failure(semantic, false, failure.getMessage(), failure.category(), null);
            }
        }
        // SSE has no durable cross-generation send fence; the verified original attempt is
        // mandatory, and queryOnly remains rejected by SkillAdapters before opening a session.
        return (SkillAdapters.Raw) session(contract, arguments, gate, callId, runId).get("result");
    }

    private static boolean streamable(Map<String, Object> contract) {
        return contract.get("mcpBinding") instanceof Map<?, ?> binding
                && "STREAMABLE_HTTP".equals(binding.get("transport"));
    }

    private Map<String, Object> streamableSession(Map<String, Object> contract, Map<String, Object> arguments,
            SkillAdapters gate, long callId, String runId, long attempt) {
        long deadline = System.nanoTime() + Duration.ofMillis(((Number) contract.get("timeoutMs")).longValue()).toNanos();
        if (!SESSIONS.tryAcquire())
            throw new SkillAdapters.Failure("QUOTA", false, "MCP本机并发会话已满，请稍后重试");
        try (var ignored = SchemaDeadline.until(deadline); var http = new BoundedMcpHttpSession(contract, deadline)) {
            var init = http.initialize();
            var tools = http.tools();
            if (arguments == null) return Map.of("protocolVersion", init.path("protocolVersion").textValue(),
                    "serverInfo", init.path("serverInfo"), "capabilities", init.path("capabilities"), "tools", tools);

            String name = text(contract, "toolName");
            var selected = tools.stream().filter(tool -> name.equals(tool.get("name"))).findFirst()
                    .orElseThrow(McpAdapter::schemaChanged);
            checkFrozenSchema(contract, selected);
            validateInput(contract, selected, arguments);
            com.fasterxml.jackson.databind.JsonNode result;
            try {
                result = http.call(name, arguments);
            } catch (McpTransport.McpTransportFailure failure) {
                if (http.callSent() && !McpTransport.Categories.AUTH_FAILED.equals(failure.category()))
                    throw unknownResult();
                throw failure;
            }
            if (result.path("isError").asBoolean()) {
                if (Boolean.TRUE.equals(object(contract.get("execution")).get("sideEffect"))) throw unknownResult();
                throw new SkillAdapters.Failure("RETRYABLE_FAILURE", false, "MCP工具返回执行错误");
            }
            var output = result.path("structuredContent");
            var content = result.path("content");
            String encoded;
            if (!output.isMissingNode()) encoded = Json.write(output);
            else if (content.isArray() && content.size() == 1 && "text".equals(content.get(0).path("type").asText()))
                encoded = content.get(0).path("text").asText();
            else encoded = Json.write(result);
            try {
                return Map.of("result", gate.read(new ByteArrayInputStream(encoded.getBytes(StandardCharsets.UTF_8)),
                        contract, callId, runId, attempt, deadline));
            } catch (IOException failure) {
                throw unknownResult();
            }
        } finally {
            SESSIONS.release();
        }
    }

    private static void validateInput(Map<String, Object> contract, Map<String, Object> selected,
            Map<String, Object> arguments) {
        try {
            SkillRules.validate(contract.get("inputSchema"), arguments);
            SkillRules.validate(selected.get("inputSchema"), arguments);
        } catch (RuntimeException invalid) {
            throw new SkillAdapters.Failure("PARAM_ERROR", false, "参数不同时符合冻结与当前MCP工具Schema");
        }
    }

    public static String schemaDigest(Object input, Object output) {
        var document = new LinkedHashMap<String, Object>();
        document.put("inputSchema", input);
        document.put("outputSchema", output);
        return Digest.sha256(Json.canonical(document));
    }

    private static void checkFrozenSchema(Map<String, Object> contract, Map<String, Object> selected) {
        if (!(contract.get("mcpBinding") instanceof Map<?, ?> binding) || !binding.containsKey("schemaDigest")) return;
        String actual = Integer.valueOf(1).equals(binding.get("schemaDigestVersion"))
                ? Digest.sha256(Json.canonical(selected.get("inputSchema")))
                : schemaDigest(selected.get("inputSchema"), selected.get("outputSchema"));
        if (!actual.equals(binding.get("schemaDigest"))) throw schemaChanged();
    }

    private static SkillAdapters.Failure schemaChanged() {
        return new SkillAdapters.Failure("PARAM_ERROR", false, "远端 MCP 工具或 Schema 已变更，请重新发现并审核",
                "MCP_TOOL_SCHEMA_CHANGED", null);
    }

    private static SkillAdapters.Failure unknownResult() {
        return new SkillAdapters.Failure("RESULT_UNKNOWN", true, "MCP调用已开始，外部效果尚未核实，禁止自动重发");
    }

    private Map<String, Object> session(
            Map<String, Object> contract,
            Map<String, Object> arguments,
            SkillAdapters gate,
            long callId,
            String runId) {
        long millis = ((Number) contract.get("timeoutMs")).longValue();
        long deadline = System.nanoTime() + Duration.ofMillis(millis).toNanos();
        boolean sideEffect = arguments != null
                && Boolean.TRUE.equals(object(contract.get("execution")).get("sideEffect"));
        boolean bound = contract.get("mcpBinding") instanceof Map<?, ?>;
        if (!SESSIONS.tryAcquire())
            throw new SkillAdapters.Failure("QUOTA", false, "MCP本机并发会话已满，请稍后重试");
        BoundedMcpSseTransport transport = null;
        McpAsyncClient client = null;
        try (var ignored = SchemaDeadline.until(deadline)) {
            String ref = Objects.toString(contract.get("authRef"), "");
            String authorization;
            try {
                authorization = ref.isBlank() ? null : "Bearer " + SecretVault.resolve(ref);
            } catch (RuntimeException denied) {
                if (bound && arguments == null)
                    throw new McpTransport.McpTransportFailure(McpTransport.Categories.AUTH_FAILED, "MCP 凭据引用不可用");
                throw denied;
            }
            transport =
                    new BoundedMcpSseTransport(text(contract, "endpoint"), authorization, deadline, contract);
            client =
                    McpClient.async(transport)
                            .requestTimeout(Duration.ofMillis(millis))
                            .initializationTimeout(Duration.ofMillis(millis))
                            .build();
            var init = client.initialize().block(transport.remaining());
            if (init == null || init.capabilities() == null || init.capabilities().tools() == null)
                throw new SkillAdapters.Failure("PARAM_ERROR", false, "MCP服务器没有声明工具能力");
            String cursor = null;
            var seen = new HashSet<String>();
            for (int page = 0; ; page++) {
                if (page >= 16)
                    throw new SkillAdapters.Failure("OUTPUT_INVALID", false, "MCP工具分页超过16页");
                var list = client.listTools(cursor).block(transport.remaining());
                if (list == null)
                    throw new SkillAdapters.Failure("OUTPUT_INVALID", false, "MCP工具列表为空响应");
                cursor = list.nextCursor();
                if (cursor == null || cursor.isBlank()) break;
                if (cursor.length() > 1024 || !seen.add(cursor))
                    throw new SkillAdapters.Failure("OUTPUT_INVALID", false, "MCP工具分页游标无效或循环");
            }
            var tools = transport.tools();
            if (tools.isEmpty() && !bound)
                throw new SkillAdapters.Failure("PARAM_ERROR", false, "MCP服务器没有可用工具");
            if (arguments == null) {
                return Map.of(
                        "protocolVersion",
                        init.protocolVersion(),
                        "serverInfo",
                        init.serverInfo(),
                        "capabilities",
                        init.capabilities(),
                        "tools",
                        tools,
                        "limits",
                        Map.of(
                                "eventBytes",
                                BoundedMcpSseTransport.EVENT_BYTES,
                                "sessionBytes",
                                BoundedMcpSseTransport.TOTAL_BYTES,
                                "events",
                                BoundedMcpSseTransport.MAX_EVENTS,
                                "tools",
                                100,
                                "pages",
                                16,
                                "schemaBytes",
                                BoundedMcpSseTransport.SCHEMA_BYTES,
                                "localSessions",
                                2));
            }
            String name = text(contract, "toolName");
            var selected =
                    tools.stream()
                            .filter(tool -> name.equals(tool.get("name")))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            bound ? schemaChanged() : new SkillAdapters.Failure(
                                                    "PARAM_ERROR", false, "绑定的MCP工具已不存在"));
            checkFrozenSchema(contract, selected);
            validateInput(contract, selected, arguments);
            var result =
                    client.callTool(new McpSchema.CallToolRequest(name, arguments))
                            .block(transport.remaining());
            if (result == null) throw new IOException("Empty MCP result");
            if (Boolean.TRUE.equals(result.isError()))
                throw new SkillAdapters.Failure(
                        sideEffect ? "RESULT_UNKNOWN" : "RETRYABLE_FAILURE",
                        sideEffect,
                        "MCP工具返回执行错误，写入效果需核实");
            byte[] bytes;
            if (result.content() != null
                    && result.content().size() == 1
                    && result.content().getFirst() instanceof McpSchema.TextContent text)
                bytes = text.text().getBytes(StandardCharsets.UTF_8);
            else bytes = Json.write(result).getBytes(StandardCharsets.UTF_8);
            return Map.of(
                    "result",
                    gate.read(
                            new ByteArrayInputStream(bytes),
                            contract,
                            callId,
                            runId,
                            1L,
                            System.nanoTime() + transport.remaining().toNanos()));
        } catch (Exception ex) {
            if (bound && arguments == null) {
                if (ex instanceof McpTransport.McpTransportFailure failure) throw failure;
                String category = transport == null ? null : transport.failureCategory();
                if (category == null) category = deadline <= System.nanoTime()
                        ? McpTransport.Categories.TIMEOUT : McpTransport.Categories.PROTOCOL_ERROR;
                throw new McpTransport.McpTransportFailure(category, "MCP SSE 握手或目录读取失败");
            }
            if (ex instanceof PlatformException denied && denied.status() == 403)
                throw new SkillAdapters.Failure("NO_PERMISSION", false, "MCP认证引用不允许用于当前租户");
            var failure =
                    transport != null && transport.failure() != null
                            ? transport.failure()
                            : ex instanceof SkillAdapters.Failure f ? f : null;
            if (failure != null
                    && Set.of("NO_PERMISSION", "QUOTA", "PARAM_ERROR").contains(failure.semantic))
                throw failure;
            boolean unknown = (sideEffect || bound) && transport != null && transport.callSent();
            if (unknown)
                throw new SkillAdapters.Failure("RESULT_UNKNOWN", true, "MCP调用已开始，外部效果尚未核实，禁止自动重发");
            if (failure != null) throw failure;
            throw new SkillAdapters.Failure("RETRYABLE_FAILURE", false, "MCP连接、协议或总时限检查失败");
        } finally {
            // Completion is actual reader/HTTP termination, not a one-second join.
            // A slow cleanup keeps this permit occupied while the API returns promptly.
            if (transport != null) transport.whenTerminated(SESSIONS::release);
            try {
                if (client != null) client.close();
            } finally {
                if (transport != null) transport.close();
                else SESSIONS.release();
            }
        }
    }
}
