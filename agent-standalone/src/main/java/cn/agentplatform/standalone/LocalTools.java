package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import cn.agentplatform.bundle.PortableDocumentTool;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion.VersionFlag;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

final class LocalTools {
    private static final Set<String> HTTP_METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
    private static final int MAX_REPLY_BYTES = 8 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final JsonSchemaFactory SCHEMAS = JsonSchemaFactory.getInstance(VersionFlag.V202012,
            builder -> builder.schemaLoaders(loaders -> loaders.add(iri -> {
                throw new IllegalArgumentException("Tool schemas require local references");
            })));
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_-]{0,63})}");
    private final Map<String, Tool> tools;
    private final LocalDocumentService documents;

    private LocalTools(Map<String, Tool> tools, LocalDocumentService documents) {
        this.tools = Map.copyOf(tools);
        this.documents = documents;
    }

    static LocalTools read(Map<String, JsonNode> frozen, JsonNode deployed, Path configDirectory) {
        return read(frozen, deployed, configDirectory, null);
    }

    static LocalTools read(Map<String, JsonNode> frozen, JsonNode deployed, Path configDirectory, LocalDocumentService documents) {
        if (frozen.isEmpty()) return new LocalTools(Map.of(), null);
        var ordinary = frozen.keySet().stream().filter(code -> !PortableDocumentTool.supports(code)).toList();
        if (!ordinary.isEmpty() && (!deployed.isObject() || !fieldNames(deployed).containsAll(ordinary))) {
            throw rejected("TOOL_BINDINGS_REQUIRED", "Configure one local binding for each enabled frozen tool");
        }
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();
        var bindings = new LinkedHashMap<String, Tool>();
        // The deployment can keep bindings for rollback. Only this signed release can make a binding executable.
        frozen.forEach((code, contract) -> bindings.put(code, new Tool(code, contract, deployed.path(code), configDirectory, client, documents)));
        return new LocalTools(bindings, documents);
    }

    LocalDocumentService documents() { return documents; }

    Set<String> codes() {
        return tools.keySet();
    }

    Map<String, JsonNode> declarations(Set<String> granted) {
        var allowed = new LinkedHashMap<String, JsonNode>();
        for (String code : granted.stream().sorted().toList()) {
            allowed.put(code, require(code).declaration.deepCopy());
        }
        return allowed;
    }

    Tool require(String code) {
        var tool = tools.get(code);
        if (tool == null) throw rejected("TOOL_NOT_DECLARED", "The tool is outside the frozen deployment");
        return tool;
    }

    record Prepared(Tool owner, URI destination, JsonNode body, JsonNode arguments) {}
    private record Mapping(List<String> path, List<String> query, String body, Set<String> fields) {}

    static final class Tool {
        private final String code;
        private final URI origin;
        private final String path;
        private final String method;
        private final String scheme;
        private final String secretRef;
        private final Path configDirectory;
        private final boolean sideEffect;
        private final String businessIntentField;
        private final int maxBytes;
        private final Duration timeout;
        private final HttpClient client;
        private final JsonNode declaration;
        private final JsonSchema inputSchema;
        private final JsonSchema outputSchema;
        private final Mapping mapping;
        private final JsonNode documentSource;
        private final String documentFilename;

        private Tool(String code, JsonNode contract, JsonNode deployed, Path directory, HttpClient client,
                     LocalDocumentService documents) {
            this.code = code;
            this.configDirectory = directory;
            this.client = client;
            this.path = contract.path("path").asText();
            this.method = contract.path("httpMethod").asText();
            this.scheme = contract.path("authScheme").asText();
            var execution = contract.path("execution");
            this.sideEffect = execution.path("sideEffect").asBoolean();
            this.businessIntentField = execution.path("approval").path("businessIntentInput").asText("");
            if (!("tools." + code).equals(contract.path("endpointRef").textValue())
                    || !"HTTP".equals(contract.path("type").textValue()) || !"SYNC".equals(contract.path("invocationKind").textValue())
                    || !execution.path("sideEffect").isBoolean() || !execution.path("readonly").isBoolean()
                    || execution.path("readonly").asBoolean() == sideEffect || !HTTP_METHODS.contains(method)
                    || !Set.of("NONE", "API_KEY", "BEARER", PortableDocumentTool.AUTH).contains(scheme)) {
                throw rejected("TOOL_CONTRACT_UNSUPPORTED", "An enabled tool requires a supported frozen HTTP contract");
            }
            this.documentSource = contract.path("documentSource").deepCopy();
            this.documentFilename = contract.path("httpMapping").path("multipart").path("files").path(0).path("filename").asText();
            if (document()) {
                if (documents == null || !PortableDocumentTool.supports(code) || !deployed.isMissingNode()) {
                    throw rejected("DOCUMENT_BINDING_INVALID", "Use the single local DOCX service configuration");
                }
                PortableDocumentTool.validate(code, contract, JSON.createObjectNode());
            } else if (!deployed.isObject() || !Set.of("origin", "secretRef").containsAll(fieldNames(deployed))) {
                throw rejected("TOOL_BINDING_INVALID", "Invalid local tool binding");
            }
            this.origin = document() ? documents.origin() : origin(deployed.path("origin"));
            this.secretRef = deployed.path("secretRef").asText("");
            if ("NONE".equals(scheme) || document()) {
                if (deployed.has("secretRef") || contract.has("secretRef")) {
                    throw rejected("TOOL_BINDING_INVALID", "This tool does not declare a credential");
                }
            } else {
                if (!("tools." + code).equals(contract.path("secretRef").textValue()) || !deployed.path("secretRef").isTextual()) {
                    throw rejected("TOOL_SECRET_UNAVAILABLE", "The frozen tool needs a local credential reference");
                }
                LocalSecret.read(secretRef, directory, "TOOL_SECRET_UNAVAILABLE");
            }
            this.timeout = Duration.ofMillis(boundedNumber(contract, "timeoutMs", 30_000, 1, 300_000));
            this.maxBytes = boundedNumber(contract, "outputMaxBytes", MAX_REPLY_BYTES, 1, MAX_REPLY_BYTES);
            var inputs = contract.path("inputSchema");
            if (!inputs.isObject() || !"object".equals(inputs.path("type").textValue())
                    || (!businessIntentField.isEmpty() && (!sideEffect || !inputs.path("properties").has(businessIntentField)))) {
                throw rejected("TOOL_CONTRACT_UNSUPPORTED", "The tool inputs require a supported frozen object schema");
            }
            this.mapping = document() ? null : mapping(contract.path("httpMapping"), path, method);
            this.inputSchema = schema(inputs);
            this.outputSchema = schema(contract.path("outputSchema"));
            var exposed = (ObjectNode) inputs.deepCopy();
            if (!businessIntentField.isEmpty()) {
                ((ObjectNode) exposed.path("properties")).remove(businessIntentField);
                var required = exposed.path("required");
                if (required.isArray()) {
                    var filtered = exposed.putArray("required");
                    required.forEach(field -> {
                        if (!businessIntentField.equals(field.textValue())) filtered.add(field);
                    });
                }
            }
            var modelTool = JSON.createObjectNode().put("type", "function");
            modelTool.putObject("function").put("name", code).put("description", contract.path("description").asText(code))
                    .set("parameters", exposed);
            this.declaration = modelTool;
        }

        String code() {
            return code;
        }

        boolean sideEffect() {
            return sideEffect;
        }

        String businessIntentField() {
            return businessIntentField;
        }

        boolean document() { return PortableDocumentTool.AUTH.equals(scheme); }

        JsonNode documentSource() { return documentSource; }

        String documentFilename() { return documentFilename; }

        int outputMaxBytes() { return maxBytes; }

        Prepared prepare(JsonNode arguments) {
            if (arguments == null || !arguments.isObject() || !inputSchema.validate(arguments).isEmpty()) {
                throw rejected("TOOL_INPUT_SCHEMA_INVALID", "Tool inputs do not satisfy the frozen schema");
            }
            if (document()) return new Prepared(this, URI.create(origin + path), null, arguments.deepCopy());
            String requestPath = path;
            var query = new StringJoiner("&");
            JsonNode body = null;
            if (mapping == null) {
                if (!Set.of("GET", "HEAD").contains(method)) body = arguments.deepCopy();
            } else {
                if (!mapping.fields().containsAll(fieldNames(arguments))) throw invalidMapping();
                for (String parameter : mapping.path()) {
                    String value = scalar(arguments.path(parameter));
                    if (value.isEmpty() || value.equals(".") || value.equals("..") || value.indexOf('/') >= 0
                            || value.indexOf('\\') >= 0 || value.indexOf('%') >= 0) throw invalidMapping();
                    requestPath = requestPath.replace("{" + parameter + "}", encode(value));
                }
                for (String parameter : mapping.query()) {
                    if (arguments.has(parameter)) query.add(encode(parameter) + "=" + encode(scalar(arguments.path(parameter))));
                }
                if (!mapping.body().isEmpty()) {
                    body = arguments.get(mapping.body());
                    if (body == null || body.isNull()) throw invalidMapping();
                    body = body.deepCopy();
                }
            }
            String queryString = query.length() == 0 ? "" : "?" + query;
            URI destination = URI.create(origin + requestPath + queryString);
            return new Prepared(this, destination, body, arguments.deepCopy());
        }

        JsonNode send(Prepared request, String dispatchKey) throws IOException, InterruptedException {
            if (document() || request.owner() != this || sideEffect && (dispatchKey == null || dispatchKey.isBlank())) {
                throw rejected("TOOL_DISPATCH_DENIED", "Tool dispatch requires the matching approved invocation");
            }
            var http = HttpRequest.newBuilder(request.destination()).timeout(timeout).header("Accept", "application/json");
            if (!"NONE".equals(scheme)) {
                String value = LocalSecret.read(secretRef, configDirectory, "TOOL_SECRET_UNAVAILABLE");
                if ("API_KEY".equals(scheme)) http.header("X-API-Key", value);
                else http.header("Authorization", "Bearer " + value);
            }
            if (dispatchKey != null) http.header("Idempotency-Key", dispatchKey);
            if (request.body() == null) {
                http.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                http.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(request.body())));
            }

            var pending = client.sendAsync(http.build(), info -> new LimitedBody(maxBytes));
            HttpResponse<byte[]> response;
            try {
                response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException expired) {
                pending.cancel(true);
                throw rejected("TOOL_TIMEOUT", "The tool did not return within the frozen timeout");
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof java.net.http.HttpTimeoutException) {
                    throw rejected("TOOL_TIMEOUT", "The tool did not return within the frozen timeout");
                }
                if (failed.getCause() instanceof InstallRejected code) throw code;
                throw rejected("TOOL_CONNECTION_UNAVAILABLE", "The configured tool endpoint did not return a response");
            } catch (InterruptedException interrupted) {
                pending.cancel(true);
                throw interrupted;
            }
            int status = response.statusCode();
            if (status == 401 || status == 403) throw rejected("TOOL_AUTH_FAILED", "The tool rejected its local credential");
            if (status == 404) throw rejected("TOOL_NOT_FOUND", "The configured tool route was not found");
            if (status < 200 || status >= 300) throw rejected("TOOL_HTTP_FAILED", "The configured tool returned an unsuccessful status");
            return validatedResult(response.body());
        }

        JsonNode validatedResult(byte[] bytes) {
            try {
                var result = JSON.readTree(bytes);
                if (result == null || !outputSchema.validate(result).isEmpty()) {
                    throw rejected("TOOL_OUTPUT_SCHEMA_INVALID", "Tool output does not satisfy the frozen schema");
                }
                return result;
            } catch (IOException malformed) {
                throw rejected("TOOL_OUTPUT_SCHEMA_INVALID", "Tool output is not valid JSON");
            }
        }
    }

    private static Mapping mapping(JsonNode source, String path, String method) {
        var placeholders = new LinkedHashSet<String>();
        var names = PATH_PARAMETER.matcher(path);
        while (names.find()) placeholders.add(names.group(1));
        String sample = PATH_PARAMETER.matcher(path).replaceAll("v");
        if (!sample.startsWith("/") || sample.startsWith("//") || sample.indexOf('\\') >= 0 || sample.indexOf('{') >= 0
                || sample.indexOf('}') >= 0 || sample.indexOf('?') >= 0 || sample.indexOf('#') >= 0) throw invalidMapping();
        try {
            URI candidate = URI.create("https://bound.invalid" + sample);
            if (!candidate.normalize().equals(candidate)) throw invalidMapping();
        } catch (IllegalArgumentException failure) {
            throw invalidMapping();
        }
        if (source.isMissingNode()) {
            if (!placeholders.isEmpty()) throw invalidMapping();
            return null;
        }
        if (!source.isObject() || !Set.of("path", "query", "body").equals(fieldNames(source))) throw invalidMapping();
        List<String> pathFields = parameters(source.path("path"));
        List<String> queryFields = parameters(source.path("query"));
        var fields = new LinkedHashSet<>(pathFields);
        if (!fields.equals(placeholders)) throw invalidMapping();
        for (String field : queryFields) {
            if (!fields.add(field)) throw invalidMapping();
        }
        var body = source.path("body");
        String bodyField = body.isNull() ? "" : body.asText("");
        if ((!body.isNull() && !body.isTextual()) || (!bodyField.isEmpty()
                && (!"body".equals(bodyField) || Set.of("GET", "HEAD").contains(method) || !fields.add(bodyField)))) {
            throw invalidMapping();
        }
        return new Mapping(pathFields, queryFields, bodyField, Set.copyOf(fields));
    }

    private static List<String> parameters(JsonNode values) {
        if (values.isNull()) return List.of();
        if (!values.isArray() || values.size() > 64) throw invalidMapping();
        var fields = new ArrayList<String>();
        for (var field : values) {
            if (!field.isTextual() || !field.textValue().matches("[A-Za-z_][A-Za-z0-9_-]{0,63}") || fields.contains(field.textValue())) {
                throw invalidMapping();
            }
            fields.add(field.textValue());
        }
        return List.copyOf(fields);
    }

    private static JsonSchema schema(JsonNode node) {
        if (!node.isObject()) throw rejected("TOOL_CONTRACT_UNSUPPORTED", "A frozen tool schema is missing");
        requireLocalReferences(node);
        return SCHEMAS.getSchema(node);
    }

    private static void requireLocalReferences(JsonNode node) {
        for (String reference : List.of("$ref", "$dynamicRef", "$recursiveRef")) {
            if (node.has(reference) && !node.path(reference).asText().startsWith("#")) {
                throw rejected("TOOL_CONTRACT_UNSUPPORTED", "Tool schemas must use local references");
            }
        }
        node.forEach(LocalTools::requireLocalReferences);
    }

    static URI origin(JsonNode value) {
        try {
            var origin = URI.create(value.textValue());
            if (!Set.of("http", "https").contains(origin.getScheme()) || origin.getHost() == null
                    || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                    || !Set.of("", "/").contains(origin.getRawPath()) || origin.getPort() == 0 || origin.getPort() > 65535) {
                throw new IllegalArgumentException();
            }
            return URI.create(origin.getScheme() + "://" + origin.getRawAuthority());
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw rejected("TOOL_BINDING_INVALID", "A tool binding must name an HTTP or HTTPS origin");
        }
    }

    private static int boundedNumber(JsonNode owner, String key, int fallback, int min, int max) {
        var node = owner.path(key);
        if (node.isMissingNode()) return fallback;
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() < min || node.intValue() > max) {
            throw rejected("TOOL_CONTRACT_UNSUPPORTED", "The tool timeout or response limit is outside the supported range");
        }
        return node.intValue();
    }

    private static String scalar(JsonNode value) {
        if ((!value.isTextual() && !value.isNumber() && !value.isBoolean()) || value.asText().length() > 4096) {
            throw invalidMapping();
        }
        return value.asText();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, UTF_8).replace("+", "%20").replace("*", "%2A");
    }

    private static Set<String> fieldNames(JsonNode node) {
        var names = new LinkedHashSet<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static InstallRejected invalidMapping() {
        return rejected("TOOL_INPUT_MAPPING_INVALID", "Tool inputs do not satisfy the frozen HTTP mapping");
    }

    private static InstallRejected rejected(String code, String message) {
        return new InstallRejected(code, message);
    }

    /** Abort a response before allocating more than the frozen output budget. */
    static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedBody(int limit) {
            this.limit = limit;
        }

        @Override public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > limit - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(rejected("TOOL_OUTPUT_SIZE_LIMIT", "The tool output exceeds the frozen limit"));
                    return;
                }
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable failure) {
            body.completeExceptionally(failure);
        }

        @Override public void onComplete() {
            body.complete(bytes.toByteArray());
        }
    }
}
