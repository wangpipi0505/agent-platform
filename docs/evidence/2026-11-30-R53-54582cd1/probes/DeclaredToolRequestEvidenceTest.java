package cn.agentplatform.model.application;

import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DeclaredToolRequestEvidenceTest extends ModelCallsPostgresTest {
    @Test
    void callbackWithAndWithoutADeclaredToolUsesTheMatchingProviderResponse() {
        behavior = "TOOLS";
        var plainChunks = new ArrayList<String>();
        var plain = service.call(request(), actor, plainChunks::add);
        assertEquals("Hello world", String.join("", plainChunks));
        assertEquals(0, Json.tree(plain).path("toolCalls").size());
        var withTool = (ObjectNode) request();
        withTool.set("toolDefinitions", Json.tree(List.of(Map.of("type", "function", "function",
                Map.of("name", "weather", "description", "public weather",
                        "parameters", Map.of("type", "object", "properties", Map.of()))))));
        var chunks = new ArrayList<String>();
        var answer = Json.tree(service.call(withTool, actor, chunks::add));
        assertEquals("weather", answer.path("toolCalls").path(0).path("name").asText());
        assertEquals(2, requests.get());
        System.out.printf("MODEL_TOOL_EVIDENCE undeclared=0 textFrames=%d declared=%d name=weather providerRequests=%d%n",
                plainChunks.size(), answer.path("toolCalls").size(), requests.get());
    }
}
