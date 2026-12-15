package cn.agentplatform.app.domain;

import cn.agentplatform.common.DocumentToolkitOperations.Operation;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Generates the EX-10 declaration from six published-version replies; performs no requests. */
public final class PlatformDocsDeclaration {
    private PlatformDocsDeclaration() {}

    public static void main(String[] args) {
        if (args.length != 5) {
            System.err.println("用法  PlatformDocsDeclaration <六项元数据 JSON> <环境> <服务来源> <包版本> <工具服务构建标识>");
            System.exit(2);
        }
        try {
            var path = Path.of(args[0]);
            if (Files.size(path) > 12L * 1024 * 1024) throw invalid("技能元数据超过读取上限");
            try (var in = Files.newInputStream(path)) {
                var input = Json.mapper().reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(in);
                String declaration = Json.canonical(generate(input, args[1], args[2], args[3], args[4]));
                System.out.write((declaration + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ex) {
            System.err.println("无法读取六项技能元数据 JSON");
            System.exit(2);
        } catch (PlatformException ex) {
            System.err.println(ex.code() + " " + ex.getMessage());
            System.exit(2);
        }
    }

    public static Map<String, Object> generate(JsonNode replies, String environment, String serviceOrigin,
                                                String version, String serviceBuild) {
        if (replies == null || !replies.isArray() || replies.size() != PlatformDocumentRoute.OPERATIONS.size())
            throw invalid("需要六份精确已发布技能元数据");
        if (environment == null || !environment.matches("[a-z][a-z0-9-]{0,31}")
                || version == null || !version.matches("[0-9]+\\.[0-9]+\\.[0-9]+")
                || serviceBuild == null || serviceBuild.isBlank() || serviceBuild.length() > 256)
            throw invalid("需要有效的环境、包版本和文档服务构建标识");
        String origin = PlatformDocumentRoute.checkedOrigin(serviceOrigin);
        var receipts = new LinkedHashMap<String, JsonNode>();
        for (var response : replies) {
            var receipt = response.has("data") && "OK".equals(response.path("code").asText())
                    ? response.path("data") : response;
            String code = receipt.path("code").asText();
            if (code.isBlank() || receipts.putIfAbsent(code, receipt) != null)
                throw invalid("技能元数据缺少编码或存在重复项");
        }

        List<Map<String, Object>> interfaces = new ArrayList<>();
        List<Map<String, Object>> tools = new ArrayList<>();
        List<Map<String, Object>> connections = new ArrayList<>();
        JsonNode guard = null;
        for (var operation : PlatformDocumentRoute.OPERATIONS) {
            var receipt = receipts.get(operation.skillCode());
            if (receipt == null) throw invalid("缺少技能元数据 " + operation.skillCode());
            connections.add(PlatformDocumentRoute.verify(operation, receipt, origin, environment, false));
            var definition = receipt.path("definition");
            if (guard == null) guard = definition.path("guard");
            if (!guard.equals(definition.path("guard"))) throw invalid("六项文档技能必须使用同一声明守卫");
            interfaces.add(Map.of("id", operation.id(), "kind", "HTTP_SYNC", "endpoint", origin + operation.path(),
                    "httpMethod", "POST", "timeoutMs", operation.timeoutMs(),
                    "contractRef", "contracts/document-toolkit/openapi.json"));
            tools.add(tool(operation, receipt));
        }
        PlatformDocumentRoute.requireSameConnection(connections);

        var declaration = new LinkedHashMap<String, Object>();
        declaration.put("apiVersion", "platform/v1");
        declaration.put("kind", "CapabilityPackage");
        declaration.put("metadata", Map.of("name", PlatformDocumentRoute.PACKAGE, "domain", "document",
                "owner", "platform", "version", version, "description", "六项受控文档读取与生成技能"));
        declaration.put("software", Map.of("system", PlatformDocumentRoute.CONNECTION, "version", serviceBuild,
                "environments", Map.of(environment, origin)));
        declaration.put("interfaces", interfaces);
        declaration.put("ontology", Map.of("mode", "NONE"));
        declaration.put("tools", tools);
        declaration.put("identity", Map.of("subjectMapping", "平台已验主体经批准连接和文档服务票据执行", "guard", guard));
        declaration.put("verification", Map.of("connection", true, "contract", true, "model", true,
                "evaluation", true, "safety", true, "concurrency", true,
                "notes", "声明配置要求执行的门禁，实际结果以 App 评测和发布回执为准"));
        declaration.put("operations", Map.of("notes", "按文档服务配置执行资源限额、回执留存和取件校验"));
        declaration.put("routeProfiles", List.of(Map.of("id", PlatformDocumentRoute.CONNECTION,
                "execution", PlatformDocumentRoute.OPERATIONS.getFirst().id(), "ontology", "none",
                "tools", PlatformDocumentRoute.OPERATIONS.stream().map(Operation::id).toList())));
        CapabilityPackage.parse(declaration);
        return declaration;
    }

    private static Map<String, Object> tool(Operation operation, JsonNode receipt) {
        var definition = receipt.path("definition");
        var execution = definition.path("execution");
        var tool = new LinkedHashMap<String, Object>();
        tool.put("id", operation.id());
        tool.put("binding", operation.id());
        tool.put("operation", operation.skillCode());
        tool.put("exposure", PlatformDocumentRoute.exposure(operation));
        tool.put("readonly", !operation.writes());
        tool.put("idempotent", !operation.writes());
        tool.put("sideEffect", operation.writes());
        tool.put("inputSchema", definition.path("inputSchema"));
        tool.put("outputSchema", definition.path("outputSchema"));
        if (definition.hasNonNull("errorSemantics")) tool.put("errorSemantics", definition.path("errorSemantics"));
        if (operation.writes()) {
            tool.put("confirmRoles", execution.path("confirmRoles"));
            tool.put("riskLevel", execution.path("approval").path("risk").asText("STANDARD"));
        }
        tool.put("skillRef", Map.of("code", operation.skillCode(), "version", receipt.path("version").intValue(),
                "sha256", receipt.path("sha256").asText()));
        // The binding service works with the same Map/List types as a deserialized EX-10 request.
        return Json.read(Json.write(tool), Map.class);
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(400, "PLATFORM_DOCS_INPUT_INVALID", message);
    }
}
