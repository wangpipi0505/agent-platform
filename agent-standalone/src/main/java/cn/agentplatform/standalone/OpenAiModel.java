package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import cn.agentplatform.execution.ChatExecution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

final class OpenAiModel implements ChatExecution.ModelPort {
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROBE_TOOL = "verify_connection";

    private final RuntimeModels.Connection connection;
    private final Path configDir;

    OpenAiModel(RuntimeModels.Connection connection, Path configDir) {
        this.connection = connection;
        this.configDir = configDir;
    }

    void probe() throws IOException {
        var request = JSON.createObjectNode().put("model", connection.modelName()).put("max_tokens", 128)
                .put("stream", false);
        var probeMessages = request.putArray("messages");
        probeMessages.addObject().put("role", "user").put("content",
                connection.capabilities().contains("tools") ? "Call verify_connection with ok set to true." : "Reply with OK.");
        if (connection.capabilities().contains("tools")) {
            var function = request.putArray("tools").addObject().put("type", "function").putObject("function");
            function.put("name", PROBE_TOOL).put("description", "Validate model tool-call support. No operation is executed.");
            var parameters = function.putObject("parameters").put("type", "object");
            parameters.putObject("properties").putObject("ok").put("type", "boolean");
            parameters.putArray("required").add("ok");
            request.putObject("tool_choice").put("type", "function").putObject("function").put("name", PROBE_TOOL);
            var message = send(request).path("choices").path(0).path("message");
            boolean confirmed = false;
            for (var call : message.path("tool_calls")) {
                var submitted = call.path("function");
                if (PROBE_TOOL.equals(submitted.path("name").asText())
                        && arguments(submitted.path("arguments")).path("ok").booleanValue()) {
                    confirmed = true;
                }
            }
            if (!confirmed) throw new InstallRejected("MODEL_CAPABILITY_UNSUPPORTED", "The model did not return the probe tool call");
        } else {
            requireText(send(request));
        }
        if (connection.capabilities().contains("json")) {
            request.remove(List.of("tool_choice", "tools"));
            probeMessages.removeAll();
            probeMessages.addObject().put("role", "user").put("content", "Reply with an empty JSON object.");
            request.putObject("response_format").put("type", "json_object");
            if (!arguments(requireText(send(request))).isObject()) {
                throw new InstallRejected("MODEL_CAPABILITY_UNSUPPORTED", "The model did not return a JSON object");
            }
        }
    }

    @Override
    public JsonNode complete(int round, ChatExecution.ModelRequest request, Consumer<String> chunks) {
        if (!connection.capabilities().containsAll(request.requiredCapabilities())) {
            throw new InstallRejected("MODEL_CAPABILITY_UNSUPPORTED", "The selected connection cannot satisfy this request");
        }
        try {
            var body = JSON.createObjectNode().put("model", connection.modelName()).put("stream", false);
            body.set("messages", JSON.valueToTree(request.messages()));
            if (!request.tools().isEmpty()) body.set("tools", JSON.valueToTree(request.tools()));
            var reply = send(body);
            var message = reply.path("choices").path(0).path("message");
            if (!message.isObject()) throw badResponse();
            String text = message.path("content").asText("");
            var normalized = JSON.createObjectNode().put("text", text).put("actualModel", connection.modelName());
            var calls = normalized.putArray("toolCalls");
            for (var call : message.path("tool_calls")) {
                var function = call.path("function");
                var normalizedCall = calls.addObject().put("id", call.path("id").asText())
                        .put("name", function.path("name").asText());
                normalizedCall.set("arguments", arguments(function.path("arguments")));
            }
            if (calls.isEmpty() && text.isBlank()) throw badResponse();
            normalized.set("usage", reply.path("usage").isObject() ? reply.path("usage") : JSON.createObjectNode());
            if (!text.isEmpty()) chunks.accept(text);
            return normalized;
        } catch (IOException error) {
            throw unavailable();
        }
    }

    private JsonNode send(JsonNode request) throws IOException {
        String base = connection.endpoint().toString().replaceFirst("/+$", "");
        String completion = base.endsWith("/v1") ? base + "/chat/completions" : base + "/v1/chat/completions";
        var http = (HttpURLConnection) URI.create(completion).toURL().openConnection();
        try {
            http.setRequestMethod("POST");
            http.setConnectTimeout(5_000);
            http.setReadTimeout(20_000);
            http.setInstanceFollowRedirects(false);
            http.setDoOutput(true);
            http.setRequestProperty("Content-Type", "application/json");
            http.setRequestProperty("Accept", "application/json");
            String credential = credential();
            if (!credential.isEmpty()) http.setRequestProperty("Authorization", "Bearer " + credential);
            byte[] body = JSON.writeValueAsBytes(request);
            http.setFixedLengthStreamingMode(body.length);
            try (var outgoing = http.getOutputStream()) {
                outgoing.write(body);
            }
            int status = http.getResponseCode();
            if (status == 401 || status == 403) {
                throw new InstallRejected("MODEL_AUTH_FAILED", "The model provider rejected the configured credential");
            }
            if (status < 200 || status >= 300) {
                throw new InstallRejected("MODEL_HTTP_FAILED", "Model connection returned HTTP " + status);
            }
            try (var incoming = http.getInputStream()) {
                byte[] bytes = incoming.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length > MAX_RESPONSE_BYTES) throw badResponse();
                var result = JSON.readTree(bytes);
                if (result == null || !result.isObject()) throw badResponse();
                return result;
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw badResponse();
        } catch (IOException unavailable) {
            throw unavailable();
        } finally {
            http.disconnect();
        }
    }

    private String credential() throws IOException {
        String reference = connection.secretRef();
        if (reference.isEmpty()) return "";
        String value;
        if (reference.startsWith("env:")) {
            value = System.getenv(reference.substring(4));
        } else {
            Path file = configDir.resolve(reference.substring(5)).normalize();
            try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(8193);
                if (bytes.length > 8192) throw secretUnavailable();
                value = new String(bytes, StandardCharsets.UTF_8).strip();
            } catch (IOException inaccessible) {
                throw secretUnavailable();
            }
        }
        if (value == null || value.isBlank() || value.length() > 8192 || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw secretUnavailable();
        }
        return value;
    }

    private static JsonNode requireText(JsonNode reply) {
        var content = reply.path("choices").path(0).path("message").path("content");
        if (!content.isTextual() || content.textValue().isBlank()) throw badResponse();
        return content;
    }

    private static JsonNode arguments(JsonNode arguments) throws IOException {
        var parsed = arguments.isTextual() ? JSON.readTree(arguments.textValue()) : arguments;
        if (parsed == null || !parsed.isObject()) throw badResponse();
        return parsed;
    }

    private static InstallRejected secretUnavailable() {
        return new InstallRejected("MODEL_SECRET_UNAVAILABLE", "The configured model secret reference is unavailable");
    }

    private static InstallRejected badResponse() {
        return new InstallRejected("MODEL_RESPONSE_INVALID", "The provider returned an invalid chat response");
    }

    private static InstallRejected unavailable() {
        return new InstallRejected("MODEL_CONNECTION_UNAVAILABLE", "Cannot connect to the configured model endpoint");
    }
}
