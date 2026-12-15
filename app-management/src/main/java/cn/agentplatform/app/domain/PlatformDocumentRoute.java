package cn.agentplatform.app.domain;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.RoleGuard;
import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** The only multi-interface EX-10 route. Frozen endpoints are compared as data and never contacted by App. */
final class PlatformDocumentRoute {
    static final String PACKAGE = "platform-docs";
    static final String CONNECTION = "doc-toolkit";
    static final List<Operation> OPERATIONS = List.of(
            new Operation("doc_docx_read",  "/v1/docx/read",   "docx.read",   false, 30_000),
            new Operation("doc_docx_write", "/v1/docx/write",  "docx.write",  true,  60_000),
            new Operation("doc_xlsx_read",  "/v1/xlsx/read",   "xlsx.read",   false, 30_000),
            new Operation("doc_xlsx_write", "/v1/xlsx/write",  "xlsx.write",  true,  60_000),
            new Operation("doc_pdf_extract", "/v1/pdf/extract", "pdf.extract", false, 60_000),
            new Operation("doc_pptx_read", "/v1/pptx/read", "pptx.read", false, 30_000));

    record Operation(String skillCode, String path, String connectionOperation, boolean writes, int timeoutMs) {
        String id() {
            return skillCode.replace('_', '-');
        }
    }

    private final String environment;
    private final String origin;
    private final Map<String, Map<String, Object>> operationInterfaces;

    private PlatformDocumentRoute(String environment, String origin, Map<String, Map<String, Object>> operationInterfaces) {
        this.environment = environment;
        this.origin = origin;
        this.operationInterfaces = Map.copyOf(operationInterfaces);
    }

    static boolean isReserved(Map<String, Object> pkg) {
        return PACKAGE.equals(Json.tree(pkg).path("metadata").path("name").asText());
    }

    static PlatformDocumentRoute select(Map<String, Object> pkg, String environment, Object environmentDeclaration,
                                        Map<String, Object> profile, List<Map<String, Object>> interfaces,
                                        List<Map<String, Object>> selected) {
        var declaration = Json.tree(pkg);
        if (!CONNECTION.equals(declaration.path("software").path("system").asText())
                || !CONNECTION.equals(profile.get("id")) || !OPERATIONS.getFirst().id().equals(profile.get("execution"))
                || interfaces.size() != OPERATIONS.size() || selected.size() != OPERATIONS.size()
                || declaration.path("tools").size() != OPERATIONS.size() || declaration.path("routeProfiles").size() != 1
                || declaration.path("software").path("environments").size() != 1
                || !declaration.path("identity").path("guard").isObject()
                || declaration.path("identity").has("outboundIdentity"))
            throw routeConflict("文档工具包必须显式声明唯一固定路线与六项操作");
        String base = checkedOrigin(environmentDeclaration);
        var byTool = new LinkedHashMap<String, Map<String, Object>>();
        for (var tool : selected) {
            var operation = operationById(tool.get("id"));
            if (!operation.id().equals(tool.get("binding")) || !operation.skillCode().equals(tool.get("operation"))
                    || Boolean.FALSE.equals(tool.get("enabled")) || !exposure(operation).equals(tool.get("exposure"))
                    || !Boolean.valueOf(!operation.writes()).equals(tool.get("readonly"))
                    || !Boolean.valueOf(operation.writes()).equals(tool.get("sideEffect"))
                    || !Boolean.valueOf(!operation.writes()).equals(tool.get("idempotent")))
                throw routeConflict("文档操作、精确入口和读写声明不符");
            var ref = Json.tree(tool).path("skillRef");
            if (!operation.skillCode().equals(ref.path("code").asText()) || !positiveVersion(ref.path("version"))
                    || !validDigest(ref.path("sha256").asText()))
                throw routeConflict("文档操作必须声明所属技能的精确版本和 SHA-256");
            var entry = interfaces.stream().filter(value -> operation.id().equals(value.get("id"))).findFirst()
                    .orElseThrow(() -> routeConflict("文档操作缺少对应的接口声明"));
            if (!"HTTP_SYNC".equals(entry.get("kind")) || !"POST".equals(entry.get("httpMethod"))
                    || !Objects.equals(base + operation.path(), entry.get("endpoint"))
                    || !Json.tree(entry.get("timeoutMs")).equals(Json.tree(operation.timeoutMs()))
                    || entry.containsKey("authRef") || entry.containsKey("reconciliation"))
                throw routeConflict("文档接口必须匹配同一来源下的固定 POST 路径及预算");
            if (byTool.putIfAbsent(operation.id(), entry) != null)
                throw routeConflict("文档路线含重复操作");
        }
        return new PlatformDocumentRoute(environment, base, byTool);
    }

    Map<String, Object> executionInterface(Map<String, Object> tool) {
        var selected = operationInterfaces.get(tool.get("id"));
        if (selected == null) throw routeConflict("工具不属于当前文档路线");
        return selected;
    }

    Map<String, Object> binding(Map<String, Object> tool, Map<String, Object> ref, Map<String, Object> actual,
                                Object declaredGuard) {
        var operation = operationById(tool.get("id"));
        var verified = verify(operation, Json.tree(actual), origin, environment);
        var definition = Json.tree(actual).path("definition");
        if (!operation.skillCode().equals(ref.get("code"))
                || !Json.tree(ref.get("version")).equals(Json.tree(actual.get("version")))
                || !Json.tree(declaredGuard).equals(definition.path("guard")))
            throw bindingConflict("精确技能版本或守卫不一致");
        var binding = new LinkedHashMap<String, Object>();
        binding.put("documentConnection", verified);
        binding.put("documentOperation", operation.connectionOperation());
        binding.put("documentUse", operation.writes() ? "write" : "read");
        return binding;
    }

    static Map<String, Object> verify(Operation operation, JsonNode actual, String origin, String environment) {
        var definition = actual.path("definition");
        var version = actual.path("version");
        String digest = actual.path("sha256").asText();
        var skillId = actual.path("skillVersionId");
        if (!operation.skillCode().equals(actual.path("code").asText()) || !positiveVersion(version)
                || !version.equals(actual.path("versionNo")) || !positiveId(skillId) || !skillId.equals(actual.path("id"))
                || !"PUBLISHED".equals(actual.path("status").asText()) || !actual.path("registered").isBoolean()
                || !actual.path("registered").booleanValue() || !definition.isObject()
                || !Set.of("DRAFT", "PUBLISHED").contains(actual.path("skillStatus").asText()))
            throw bindingConflict("缺少当前已发布且注册的精确技能回执");
        if (!validDigest(digest) || !digest.equals(actual.path("digest").asText())
                || !digest.equals(Digest.sha256(Json.canonical(definition))))
            throw new PlatformException(409, "CAPABILITY_BINDING_DIGEST_MISMATCH", "文档技能回执与精确契约摘要不一致");
        var guard = definition.path("guard");
        if (!"HTTP".equals(definition.path("type").asText()) || !"SYNC".equals(definition.path("invocationKind").asText())
                || !"POST".equals(definition.path("httpMethod").asText()) || !"NONE".equals(definition.path("authScheme").asText())
                || definition.hasNonNull("authRef") && (!definition.path("authRef").isTextual()
                    || !definition.path("authRef").asText().isBlank())
                || !(origin + operation.path()).equals(definition.path("endpoint").asText())
                || !definition.path("timeoutMs").isIntegralNumber() || !definition.path("timeoutMs").canConvertToInt()
                || definition.path("timeoutMs").asInt(-1) != operation.timeoutMs() || !guard.isObject()
                || !definition.path("inputSchema").isObject() || !definition.path("outputSchema").isObject())
            throw bindingConflict("已发布的文档技能入口或守卫不匹配");
        try {
            RoleGuard.parse(guard);
        } catch (IllegalArgumentException invalid) {
            throw bindingConflict("已发布文档技能守卫形状无效");
        }
        var execution = definition.path("execution");
        if (!flag(execution.path("readonly"), !operation.writes()) || !flag(execution.path("sideEffect"), operation.writes())
                || !flag(execution.path("idempotent"), !operation.writes())
                || !(operation.writes() ? "CONFIRM_REQUIRED" : "READ_ONLY").equals(definition.path("riskLevel").asText()))
            throw bindingConflict("已发布文档技能读写策略不匹配");
        if (operation.writes()) verifyWriteContract(definition, origin);
        if (definition.has("importSource")) {
            var source = definition.path("importSource");
            var identifier = source.path("operationId").asText(source.path("toolCode").asText());
            if (!operation.skillCode().equals(identifier)
                    || source.has("path") && !operation.path().equals(source.path("path").asText())
                    || source.has("method") && !"POST".equals(source.path("method").asText()))
                throw bindingConflict("文档技能的原生接口来源不匹配");
        }
        var refs = definition.path("bindingRefs");
        if (!refs.isArray() || refs.size() != 1) throw bindingConflict("文档技能必须冻结一个批准连接引用");
        var ref = refs.get(0);
        if (!CONNECTION.equals(ref.path("profileId").asText()) || !CONNECTION.equals(ref.path("bindingId").asText())
                || !positiveVersion(ref.path("profileRev")) || !positiveVersion(ref.path("bindingRev"))
                || !operation.connectionOperation().equals(ref.path("operation").asText())
                || !environment.equals(ref.path("environment").asText()) || ref.has("tenantId")
                || ref.has("resolutionDigest") && !validDigest(ref.path("resolutionDigest").asText()))
            throw bindingConflict("文档技能连接、环境或受权操作不匹配");
        return Map.of("profileId", CONNECTION, "profileRev", ref.path("profileRev").intValue(),
                "bindingId", CONNECTION, "bindingRev", ref.path("bindingRev").intValue(), "environment", environment);
    }

    private static void verifyWriteContract(JsonNode definition, String origin) {
        var receipt = definition.path("reconciliation");
        var artifacts = definition.path("returnSpec").path("artifactSources");
        var output = artifacts.path("$.outputFileId").path("retrieve");
        if (!definition.path("execution").path("confirmRoles").isArray()
                || definition.path("execution").path("confirmRoles").isEmpty()
                || !"SINGLE_STEP".equals(definition.path("execution").path("approval").path("mode").asText("SINGLE_STEP"))
                || !(origin + "/v1/receipts/{idempotencyKey}").equals(receipt.path("endpoint").asText())
                || !"GET".equals(receipt.path("method").asText("GET"))
                || !"$.requestId".equals(receipt.path("idempotencyKeyPath").asText())
                || !"$.state".equals(receipt.path("donePath").asText())
                || !"SUCCEEDED".equals(receipt.path("doneValue").asText())
                || !"NOT_APPLIED".equals(receipt.path("notAppliedValue").asText())
                || !"$.result".equals(receipt.path("resultPath").asText())
                || artifacts.size() != 1 || !(origin + "/v1/files/{value}/download").equals(output.path("url").asText())
                || !"GET".equals(output.path("method").asText()) || !"NONE".equals(output.path("authScheme").asText()))
            throw bindingConflict("文档写入必须绑定本服务的确认、只读回执和产物下载");
    }

    static void requireSameConnection(List<?> connections) {
        if (connections.size() != OPERATIONS.size() || connections.stream().anyMatch(Objects::isNull)
                || new HashSet<>(connections).size() != 1)
            throw bindingConflict("六项文档技能必须使用同一连接档案和环境绑定修订");
    }

    static String checkedOrigin(Object value) {
        if (!(value instanceof String text)) throw routeConflict("文档环境必须明确声明服务来源");
        try {
            var uri = URI.create(text);
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !"".equals(uri.getRawPath()) || uri.getPort() == 0 || uri.getPort() > 65535)
                throw routeConflict("文档环境只允许无路径、查询或凭据的服务来源");
        } catch (IllegalArgumentException invalid) {
            throw routeConflict("无效文档服务来源");
        }
        return text;
    }

    static String exposure(Operation operation) {
        return operation.writes() ? "WRITE_WITH_APPROVAL" : "READ_ONLY";
    }

    private static Operation operationById(Object id) {
        return OPERATIONS.stream().filter(operation -> operation.id().equals(id)).findFirst()
                .orElseThrow(() -> routeConflict("文档路线只接受六项固定操作"));
    }

    private static boolean positiveVersion(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0;
    }

    private static boolean positiveId(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0;
    }

    private static boolean validDigest(String digest) {
        return digest.matches("[a-f0-9]{64}");
    }

    private static boolean flag(JsonNode value, boolean expected) {
        return value.isBoolean() && expected == value.booleanValue();
    }

    private static PlatformException routeConflict(String message) {
        return new PlatformException(409, "CAPABILITY_ROUTE_BINDING_CONFLICT", message);
    }

    private static PlatformException bindingConflict(String message) {
        return new PlatformException(409, "CAPABILITY_BINDING_CONFLICT", message);
    }
}
