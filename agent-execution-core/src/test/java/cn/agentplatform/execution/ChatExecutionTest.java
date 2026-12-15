package cn.agentplatform.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ChatExecutionTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void persistsRequestsBeforeDispatchAndReplaysToolResultsInTheirOriginalOrder() throws Exception {
        JsonNode toolAnswer = mapper.readTree("""
                {"text":"","toolCalls":[{"id":"c2","name":"read","arguments":{"key":"a"}},
                                       {"id":"c1","name":"read","arguments":{"key":"b"}}]}
                """);
        JsonNode done = mapper.readTree("{\"text\":\"done\",\"toolCalls\":[]}");
        JsonNode declaration = mapper.readTree("{\"type\":\"function\",\"function\":{\"name\":\"read\"}}");
        var actions = new ArrayList<String>();
        var models = new AtomicInteger();
        var result = ChatExecution.run(new ChatExecution.Definition("primary", Set.of("chat", "tools"),
                        Map.of("read", declaration), 3),
                List.of(Map.of("role", "user", "content", "local synthetic prompt")),
                (round, request, chunks) -> {
                    actions.add("model:" + round);
                    assertEquals("primary", request.slot());
                    assertEquals(Set.of("chat", "tools"), request.requiredCapabilities());
                    if (models.incrementAndGet() == 1) return toolAnswer;
                    assertEquals("c2", request.messages().get(2).get("tool_call_id"));
                    assertEquals("c1", request.messages().get(3).get("tool_call_id"));
                    return done;
                },
                invocation -> {
                    actions.add("tool:" + invocation.sequence());
                    return TextNode.valueOf(invocation.arguments().path("key").asText());
                },
                new ChatExecution.Events() {
                    @Override
                    public void modelRequested(int round, ChatExecution.ModelRequest request) {
                        actions.add("request:" + round);
                    }

                    @Override
                    public void modelReturned(int round, JsonNode answer) {
                        actions.add("response:" + round);
                    }

                    @Override
                    public void toolRequested(ChatExecution.ToolInvocation invocation) {
                        actions.add("dispatch:" + invocation.sequence());
                    }

                    @Override
                    public void toolReturned(ChatExecution.ToolInvocation invocation, JsonNode result) {
                        actions.add("receipt:" + invocation.sequence());
                    }
                }, chunk -> {});

        assertEquals(done, result);
        assertEquals(List.of("request:0", "model:0", "response:0", "dispatch:1", "tool:1", "receipt:1",
                "dispatch:2", "tool:2", "receipt:2", "request:1", "model:1", "response:1"), actions);
    }

    @Test
    void deniesUndeclaredToolsBeforeRecordingOrInvokingAnOutboundCall() throws Exception {
        var reply = mapper.readTree("{\"text\":\"\",\"toolCalls\":[{\"id\":\"c1\",\"name\":\"other\",\"arguments\":{}}]}");
        var calls = new AtomicInteger();
        var rejection = assertThrows(IllegalArgumentException.class, () -> ChatExecution.run(
                new ChatExecution.Definition("primary", Set.of("chat"), Map.of(), 1), List.of(),
                (round, request, chunks) -> reply, invocation -> {
                    calls.incrementAndGet();
                    return TextNode.valueOf("unexpected");
                }, new ChatExecution.Events() {
                    @Override
                    public void toolRequested(ChatExecution.ToolInvocation invocation) {
                        calls.incrementAndGet();
                    }
                }, chunk -> {}));
        assertEquals("TOOL_NOT_DECLARED", rejection.getMessage());
        assertEquals(0, calls.get());
    }
}
