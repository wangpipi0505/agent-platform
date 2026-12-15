package cn.agentplatform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/** A chat turn over the model slot and tool declarations admitted by its deployment. */
public final class ChatExecution {
    public record Definition(String slot, Set<String> requiredCapabilities, Map<String, JsonNode> tools, int maxRounds) {
        public Definition {
            requiredCapabilities = Set.copyOf(requiredCapabilities);
            tools = Collections.unmodifiableMap(new LinkedHashMap<>(tools));
            if (slot == null || slot.isBlank() || maxRounds < 1 || !requiredCapabilities.contains("chat")
                    || !tools.isEmpty() && !requiredCapabilities.contains("tools")) {
                throw new IllegalArgumentException("CHAT_DEFINITION_INVALID");
            }
            tools.forEach((name, tool) -> {
                if (name == null || name.isBlank() || tool == null || !"function".equals(tool.path("type").asText())
                        || !name.equals(tool.path("function").path("name").asText())) {
                    throw new IllegalArgumentException("TOOL_DEFINITION_INVALID");
                }
            });
        }
    }

    public record ModelRequest(String slot, Set<String> requiredCapabilities, List<Map<String, Object>> messages,
            List<JsonNode> tools) {}

    public record ToolInvocation(int round, int sequence, String callId, String name, JsonNode arguments) {}

    @FunctionalInterface
    public interface ModelPort {
        JsonNode complete(int round, ModelRequest request, Consumer<String> chunks);
    }

    @FunctionalInterface
    public interface ToolPort {
        /** Resolve the frozen implementation and enforce the current execution grant before sending. */
        JsonNode invoke(ToolInvocation invocation);
    }

    public interface Events {
        default void modelRequested(int round, ModelRequest request) {}
        default void modelReturned(int round, JsonNode answer) {}
        default void toolRequested(ToolInvocation invocation) {}
        default void toolReturned(ToolInvocation invocation, JsonNode result) {}
    }

    private ChatExecution() {}

    public static JsonNode run(Definition definition, List<Map<String, Object>> messages, ModelPort model,
            ToolPort tools, Events events, Consumer<String> chunks) {
        var transcript = new ArrayList<>(messages);
        var declarations = List.copyOf(definition.tools().values());
        var rounds = new ToolCallRounds();
        Set<String> callIds = new HashSet<>();
        int sequence = 0;
        for (int round = 0; round < definition.maxRounds(); round++) {
            var request = new ModelRequest(definition.slot(), definition.requiredCapabilities(),
                    List.copyOf(transcript), declarations);
            events.modelRequested(round, request);
            JsonNode answer = model.complete(round, request, chunks);
            if (answer == null || !answer.path("text").isTextual() || !answer.path("toolCalls").isArray()) {
                throw new IllegalArgumentException("MODEL_RESPONSE_INVALID");
            }
            events.modelReturned(round, answer);
            var calls = answer.path("toolCalls");
            if (calls.isEmpty()) {
                return answer;
            }
            if (rounds.record(calls)) {
                throw new IllegalArgumentException("NO_PROGRESS");
            }

            transcript.add(ToolCallRounds.assistantMessage(answer.path("text").textValue(), calls));
            for (JsonNode call : calls) {
                String name = call.path("name").asText();
                if (!definition.tools().containsKey(name)) {
                    throw new IllegalArgumentException("TOOL_NOT_DECLARED");
                }
                String id = call.path("id").asText();
                var arguments = call.path("arguments");
                if (id.isBlank() || !callIds.add(id) || !arguments.isObject()) {
                    throw new IllegalArgumentException("TOOL_CALL_INVALID");
                }
                var invocation = new ToolInvocation(round, ++sequence, id, name, arguments);
                events.toolRequested(invocation);
                JsonNode result = Objects.requireNonNull(tools.invoke(invocation), "Missing structured tool receipt");
                events.toolReturned(invocation, result);
                transcript.add(ToolCallRounds.toolMessage(call, result.toString()));
            }
        }
        throw new IllegalArgumentException("BUDGET_STEPS");
    }
}
