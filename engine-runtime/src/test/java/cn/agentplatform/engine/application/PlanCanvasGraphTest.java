package cn.agentplatform.engine.application;

import cn.agentplatform.common.Json;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PlanCanvasGraphTest {
    @Test
    void carriesAFixedSkillAndBothBranchTargetsIntoAnExecutableGraph() {
        var digest = "2".repeat(64);
        var plan = Json.read("""
                {"steps":[
                  {"stepId":"choose","kind":"CONDITION","targetRef":"expr:true","branches":[{"when":"true","to":"yes"},{"else":"no"}]},
                  {"stepId":"yes","kind":"SKILL","targetRef":"skill:lookup@2#%s","dependsOn":["choose"],"inputBindings":{"limit":7}},
                  {"stepId":"no","kind":"SKILL","targetRef":"skill:lookup@2#%s","dependsOn":["choose"]}]}
                """.formatted(digest, digest));
        var converted = Json.tree(PlanCanvasGraph.convert(plan, "VALID"));
        assertTrue(converted.at("/validation/ok").asBoolean(), converted::toString);
        assertEquals("TASK", converted.at("/definition/trigger").asText());
        assertEquals("start", converted.at("/definition/entry").asText());
        assertEquals("n_yes", converted.at("/definition/nodes/1/branches/0/to").asText());
        assertEquals("n_no", converted.at("/definition/nodes/1/branches/1/else").asText());
        assertEquals(digest, converted.at("/definition/nodes/2/skillRef/sha256").asText());
        assertEquals(7, converted.at("/definition/nodes/2/args/limit").asInt());
    }

    @Test
    void reportsUnsupportedTargetsAndMissingOutputContractsAsBlockingIssues() {
        var plan = Json.read("""
                {"steps":[{"stepId":"nested","kind":"FLOW","targetRef":"flow:old","outputSchemaRef":"math@7"}]}
                """);
        var converted = Json.tree(PlanCanvasGraph.convert(plan, "VALID"));
        assertFalse(converted.at("/validation/ok").asBoolean());
        assertEquals("nested", converted.at("/validation/issues/0/stepId").asText());
        assertEquals("UNSUPPORTED_STEP_KIND", converted.at("/validation/issues/0/code").asText());
        assertEquals("outputSchemaRef", converted.at("/validation/issues/1/field").asText());
    }
}
