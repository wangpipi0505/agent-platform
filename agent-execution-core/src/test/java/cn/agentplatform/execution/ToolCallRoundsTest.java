package cn.agentplatform.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolCallRoundsTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void stallsOnTheThirdConsecutiveEquivalentRoundEvenWithNewCallIds() throws Exception {
        var rounds = new ToolCallRounds();
        assertFalse(rounds.record(calls("first", "OPEN")));
        assertFalse(rounds.record(calls("second", "OPEN")));
        assertTrue(rounds.record(calls("third", "OPEN")));

        assertFalse(rounds.record(calls("fourth", "CLOSED")));
        assertFalse(rounds.record(calls("fifth", "OPEN")));
    }

    @Test
    void preservesTheAssistantAndToolTranscriptInModelCallOrder() throws Exception {
        JsonNode calls = mapper.readTree("""
                [
                  {"id":"b","name":"read-queue","arguments":{"state":"OPEN"}},
                  {"id":"a","name":"read-summary","arguments":{}}
                ]
                """);
        assertEquals(Map.of(
                "role", "assistant", "content", "Checking both sources", "tool_calls", List.of(
                        Map.of("id", "b", "type", "function", "function",
                                Map.of("name", "read-queue", "arguments", "{\"state\":\"OPEN\"}")),
                        Map.of("id", "a", "type", "function", "function",
                                Map.of("name", "read-summary", "arguments", "{}")))),
                ToolCallRounds.assistantMessage("Checking both sources", calls));
        assertEquals(Map.of("role", "tool", "tool_call_id", "b", "content", "{\"count\":1}"),
                ToolCallRounds.toolMessage(calls.get(0), "{\"count\":1}"));
    }

    private JsonNode calls(String id, String state) {
        var calls = mapper.createArrayNode();
        calls.addObject().put("id", id).put("name", "read-queue").putObject("arguments").put("state", state);
        return calls;
    }
}
