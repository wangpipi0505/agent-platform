package cn.agentplatform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;

/** Tool transcript and progress rules shared by a single live turn. */
public final class ToolCallRounds {
    private static final int NO_PROGRESS_ROUNDS = 3;
    private final MessageDigest digest = sha256();
    private byte[] previous;
    private int consecutive;

    /**
     * Take an ordered fingerprint of tool names and arguments. Model-generated call IDs can
     * change on every round, so the fingerprint excludes them. A new turn starts a new counter.
     */
    public boolean record(JsonNode calls) {
        var source = new StringBuilder();
        for (JsonNode call : calls) {
            source.append(call.path("name").asText()).append('\n');
            source.append(call.path("arguments")).append('\n');
        }
        byte[] fingerprint = digest.digest(source.toString().getBytes(StandardCharsets.UTF_8));
        consecutive = Arrays.equals(previous, fingerprint) ? consecutive + 1 : 1;
        previous = fingerprint;
        return consecutive >= NO_PROGRESS_ROUNDS;
    }

    public static Map<String, Object> assistantMessage(String text, JsonNode calls) {
        var transcriptCalls = new ArrayList<>();
        for (JsonNode call : calls) {
            transcriptCalls.add(Map.of(
                    "id", call.path("id").asText(),
                    "type", "function",
                    "function", Map.of(
                            "name", call.path("name").asText(),
                            "arguments", call.path("arguments").toString())));
        }
        return Map.of("role", "assistant", "content", text, "tool_calls", transcriptCalls);
    }

    public static Map<String, Object> toolMessage(JsonNode call, String visibleResult) {
        return Map.of("role", "tool", "tool_call_id", call.path("id").asText(), "content", visibleResult);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Java runtime lacks SHA-256", unavailable);
        }
    }
}
