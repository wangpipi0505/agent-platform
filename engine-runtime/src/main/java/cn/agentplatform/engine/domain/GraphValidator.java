package cn.agentplatform.engine.domain;

import cn.agentplatform.common.graph.FlowGraphValidation;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

public final class GraphValidator {
    public List<Map<String, Object>> validate(JsonNode graph) {
        return FlowGraphValidation.validate(graph);
    }
}
