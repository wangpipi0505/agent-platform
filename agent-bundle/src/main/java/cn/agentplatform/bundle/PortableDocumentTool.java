package cn.agentplatform.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.List;
import java.util.Set;

/** Translates the fixed, approved DOCX wire protocol to a deployment-bound Bundle contract. */
public final class PortableDocumentTool {
    public static final String MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    public static final String AUTH = "DOC_TOOLKIT_OFFLINE";
    public static final String CAPABILITY = "tool.document.docx";
    public static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    public static final String FILE_ROUTE = "/v1/files/{value}/download";
    public static final String RECEIPT_ROUTE = "/v1/receipts/{idempotencyKey}";
    private static final String READ = "doc_docx_read";
    private static final String WRITE = "doc_docx_write";
    private static final String OUTPUT = "$.outputFileId";
    private static final Set<String> COPY = Set.of("type", "invocationKind", "httpMethod", "name", "description",
            "riskLevel", "inputSchema", "outputSchema", "guard", "execution", "httpMapping", "timeoutMs", "outputMaxBytes");

    private PortableDocumentTool() {}

    public static boolean supports(String code) {
        return READ.equals(code) || WRITE.equals(code);
    }

    public static ObjectNode freeze(String code, JsonNode definition, JsonNode reference) {
        requireOperation(code, definition);
        String path = path(code);
        String origin = contractOrigin(definition.path("endpoint").asText(), path);
        var approved = definition.path("bindingRefs");
        var binding = approved.path(0);
        if (!"NONE".equals(definition.path("authScheme").textValue())
                || (definition.hasNonNull("authRef") && !definition.path("authRef").asText().isBlank())
                || !approved.isArray() || approved.size() != 1
                || !"doc-toolkit".equals(binding.path("profileId").textValue())
                || !"doc-toolkit".equals(binding.path("bindingId").textValue())
                || !positive(binding.path("profileRev")) || !positive(binding.path("bindingRev"))
                || binding.path("environment").asText().isBlank()
                || !operation(code).equals(binding.path("operation").textValue())) throw unsupported();
        requireResult(code, definition, origin);

        var portable = JsonNodeFactory.instance.objectNode().put("endpointRef", "tools." + code)
                .put("path", path).put("authScheme", AUTH);
        definition.properties().stream().filter(entry -> COPY.contains(entry.getKey()))
                .forEach(entry -> portable.set(entry.getKey(), entry.getValue().deepCopy()));
        var source = portable.putObject("documentSource");
        source.set("skillVersionId", reference.path("skillVersionId").deepCopy());
        source.set("sha256", reference.path("sha256").deepCopy());
        if (WRITE.equals(code)) {
            var returnSpec = (ObjectNode) definition.path("returnSpec").deepCopy();
            var retrieve = (ObjectNode) returnSpec.path("artifactSources").path(OUTPUT).path("retrieve");
            retrieve.put("url", FILE_ROUTE);
            var receipt = (ObjectNode) definition.path("reconciliation").deepCopy();
            receipt.put("endpoint", RECEIPT_ROUTE);
            portable.set("returnSpec", returnSpec);
            portable.set("reconciliation", receipt);
        }
        validate(code, portable, reference);
        return portable;
    }

    public static void validate(String code, JsonNode portable, JsonNode reference) {
        requireOperation(code, portable);
        var source = portable.path("documentSource");
        if (!AUTH.equals(portable.path("authScheme").textValue())
                || !("tools." + code).equals(portable.path("endpointRef").textValue())
                || !path(code).equals(portable.path("path").textValue())
                || portable.properties().stream().anyMatch(entry -> !COPY.contains(entry.getKey())
                    && !Set.of("endpointRef", "path", "authScheme", "documentSource", "returnSpec", "reconciliation").contains(entry.getKey()))
                || !source.isObject() || source.size() != 2 || !positive(source.path("skillVersionId"))
                || !source.path("sha256").asText().matches("[a-f0-9]{64}")
                || reference.has("skillVersionId") && !source.path("skillVersionId").equals(reference.path("skillVersionId"))
                || reference.has("sha256") && !source.path("sha256").equals(reference.path("sha256"))) throw unsupported();
        requireResult(code, portable, "");
    }

    private static void requireOperation(String code, JsonNode contract) {
        if (!supports(code)) throw unsupported();
        boolean write = WRITE.equals(code);
        var execution = contract.path("execution");
        var approval = execution.path("approval");
        var input = contract.path("inputSchema");
        var tool = contract.path("httpMapping");
        var form = tool.path("multipart");
        var field = form.path("fields").path(0);
        var file = form.path("files").path(0);
        String argument = write ? "templateArtifactId" : "artifactId";
        String intent = approval.path("businessIntentInput").asText("");
        var required = input.path("required");
        if (!"HTTP".equals(contract.path("type").textValue()) || !"SYNC".equals(contract.path("invocationKind").textValue())
                || !"POST".equals(contract.path("httpMethod").textValue())
                || !(write ? "CONFIRM_REQUIRED" : "READ_ONLY").equals(contract.path("riskLevel").textValue())
                || !flag(execution.path("readonly"), !write) || !flag(execution.path("sideEffect"), write)
                || !flag(execution.path("idempotent"), !write) || !contract.path("guard").isObject()
                || write && (!execution.path("confirmRoles").isArray() || execution.path("confirmRoles").isEmpty()
                    || !"SINGLE_STEP".equals(approval.path("mode").asText("SINGLE_STEP")))
                || !contract.path("timeoutMs").isIntegralNumber() || contract.path("timeoutMs").longValue() != (write ? 60000 : 30000)
                || !input.isObject() || !"object".equals(input.path("type").textValue()) || !required.isArray()
                || !contains(required, "params") || contains(required, argument) == write
                || !"string".equals(input.path("properties").path("params").path("type").textValue())
                || !"string".equals(input.path("properties").path(argument).path("type").textValue())
                || write && (!intent.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || Set.of("params", argument).contains(intent)
                    || !"string".equals(input.path("properties").path(intent).path("type").textValue()))
                || !write && !intent.isEmpty()
                || !contract.path("outputSchema").isObject()) throw unsupported();
        if (!tool.isObject() || tool.properties().stream().anyMatch(entry -> !"multipart".equals(entry.getKey())
                    && (!Set.of("path", "query", "body").contains(entry.getKey())
                        || !(entry.getValue().isNull() || entry.getValue().isArray() && entry.getValue().isEmpty())))
                || !form.isObject() || form.size() != 2 || !single(form.path("fields")) || !single(form.path("files"))
                || field.size() != 2 || !"params".equals(field.path("name").textValue()) || !"params".equals(field.path("from").textValue())
                || !"file".equals(file.path("name").textValue()) || !argument.equals(file.path("from").textValue())
                || !file.path("filename").asText().matches("[A-Za-z0-9_-]{1,64}\\.docx")
                || !positive(file.path("maxBytes")) || file.path("maxBytes").longValue() != MAX_FILE_BYTES
                || !single(file.path("allowedContentTypes")) || !MIME.equals(file.path("allowedContentTypes").path(0).textValue())
                || (file.has("required") ? !flag(file.path("required"), !write) : write)
                || file.size() != (file.has("required") ? 6 : 5)) throw unsupported();
    }

    private static void requireResult(String code, JsonNode contract, String origin) {
        var result = contract.path("returnSpec");
        var receipt = contract.path("reconciliation");
        if (READ.equals(code)) {
            // The platform's registered read contract uses empty objects for absent write-only sections.
            if (!absentSection(result) || !absentSection(receipt)) throw unsupported();
            return;
        }
        var sources = result.path("artifactSources");
        var source = sources.path(OUTPUT);
        var retrieve = source.path("retrieve");
        if (result.size() != 2 || !single(result.path("fileRefPaths")) || !contains(result.path("fileRefPaths"), OUTPUT)
                || sources.size() != 1 || source.size() != 2 || !MIME.equals(source.path("contentType").textValue())
                || retrieve.size() != 3 || !(origin + FILE_ROUTE).equals(retrieve.path("url").textValue())
                || !"GET".equals(retrieve.path("method").textValue()) || !"NONE".equals(retrieve.path("authScheme").textValue())
                || receipt.size() != (receipt.has("method") ? 7 : 6) || !"GET".equals(receipt.path("method").asText("GET"))
                || !(origin + RECEIPT_ROUTE).equals(receipt.path("endpoint").textValue())
                || !"$.requestId".equals(receipt.path("idempotencyKeyPath").textValue())
                || !"$.state".equals(receipt.path("donePath").textValue()) || !"SUCCEEDED".equals(receipt.path("doneValue").textValue())
                || !"NOT_APPLIED".equals(receipt.path("notAppliedValue").textValue())
                || !"$.result".equals(receipt.path("resultPath").textValue())) throw unsupported();
    }

    private static String contractOrigin(String endpoint, String path) {
        try {
            var uri = URI.create(endpoint);
            if (Set.of("http", "https").contains(uri.getScheme()) && uri.getHost() != null
                    && path.equals(uri.getRawPath()) && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535) {
                return uri.getScheme() + "://" + uri.getRawAuthority();
            }
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw unsupported();
        }
        throw unsupported();
    }

    private static String operation(String code) { return WRITE.equals(code) ? "docx.write" : "docx.read"; }
    private static String path(String code) { return "/v1/" + operation(code).replace('.', '/'); }
    private static boolean single(JsonNode value) { return value.isArray() && value.size() == 1; }
    private static boolean absentSection(JsonNode value) {
        return value.isMissingNode() || value.isNull() || (value.isObject() && value.isEmpty());
    }
    private static boolean flag(JsonNode value, boolean expected) { return value.isBoolean() && value.booleanValue() == expected; }
    private static boolean positive(JsonNode value) { return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0; }
    private static boolean contains(JsonNode list, String item) {
        for (var value : list) if (item.equals(value.textValue())) return true;
        return false;
    }

    private static BundleRejectedException unsupported() {
        return new BundleRejectedException("BUNDLE_DOCUMENT_CONTRACT_INVALID", "DOCX requires the fixed offline document contract");
    }
}
