package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

class FlowSkillBoundaryTest {
    @Test
    void grantsOnlyRegisteredReadOnlyHttpWithoutAlternateConnections() {
        var contract = new LinkedHashMap<String, Object>(Map.of("type", "HTTP", "invocationKind", "SYNC",
                "execution", Map.of("readonly", true, "sideEffect", false)));
        var registration = Json.tree(Map.of("trigger_type", "TASK"));
        assertDoesNotThrow(() -> SkillExecution.requireReadOnlyFlowHttp(contract, registration));
        for (String type : List.of("PROCESS", "MCP", "ALGORITHM")) {
            contract.put("type", type);
            denied(contract, Map.of("trigger_type", "TASK"));
        }
        contract.put("type", "HTTP");
        for (String trigger : List.of("EVALUATION", "DEBUG", "CHAT")) denied(contract, Map.of("trigger_type", trigger));
        denied(contract, Map.of("trigger_type", "TASK", "controlled_draft_skill_version_id", 17));
        denied(contract, Map.of("trigger_type", "TASK", "bindingRefs", List.of(Map.of("profileId", "different"))));
        contract.put("execution", Map.of("readonly", true, "sideEffect", true));
        denied(contract, Map.of("trigger_type", "TASK"));
    }

    private static void denied(Map<String, Object> contract, Map<String, Object> admission) {
        var error = assertThrows(PlatformException.class,
                () -> SkillExecution.requireReadOnlyFlowHttp(contract, Json.tree(admission)));
        assertEquals("FLOW_SKILL_OUTBOUND_DENIED", error.code());
    }
}
