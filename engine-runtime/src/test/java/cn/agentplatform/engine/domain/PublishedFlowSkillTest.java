package cn.agentplatform.engine.domain;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.IntegrationTaskRoutes;
import cn.agentplatform.common.authority.ResourceBinding;
import cn.agentplatform.common.authority.ServiceCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class PublishedFlowSkillTest {
    private static final String ROOT_DIGEST = "b".repeat(64);

    @Test
    void narrowIntegrationShapeRequiresTheExactPublishedNodePin() {
        var published = publication();
        assertThrows(PlatformException.class, () -> GraphRules.requirePublishedFlow(published));
        GraphRules.requireIntegrationFlowSkills(published);
        var pin = GraphRules.integrationFlowPin(published, published.at("/definition/nodes/1"));
        assertEquals(17, pin.path("skillVersionId").asInt());
        assertEquals("lookup", pin.path("code").asText());

        var tampered = (ObjectNode) published.at("/definition/nodes/1").deepCopy();
        tampered.withObject("skillRef").put("version", 3);
        assertThrows(PlatformException.class, () -> GraphRules.integrationFlowPin(published, tampered));
        ((ObjectNode) published.at("/dependencyVersions/skillRefs/0")).put("enabled", false);
        assertThrows(PlatformException.class, () -> GraphRules.requireIntegrationFlowSkills(published));
    }

    @Test
    void rejectsUnboundAdditionalNodeAndAnyLlmInTheReadOnlySkillSlice() {
        var extra = publication();
        ((com.fasterxml.jackson.databind.node.ArrayNode) extra.at("/definition/nodes"))
                .add(Json.read("{\"id\":\"other\",\"type\":\"SKILL\",\"skillRef\":{\"code\":\"other\",\"version\":1}}"));
        assertThrows(PlatformException.class, () -> GraphRules.requireIntegrationFlowSkills(extra));
        var llm = publication();
        ((ObjectNode) llm.at("/definition/nodes/2")).put("type", "LLM");
        assertThrows(PlatformException.class, () -> GraphRules.requireIntegrationFlowSkills(llm));
    }

    @Test
    void integrationAuthorityAllowsOnlyDedicatedEngineToSkillActions() {
        var root = new ResourceBinding("app-version", "flow@2", ROOT_DIGEST);
        assertTrue(IntegrationTaskRoutes.downstream("engine", new ServiceCall("skill", "skill.flow.execute", root)));
        assertTrue(IntegrationTaskRoutes.downstream("engine", new ServiceCall("skill", "skill.flow.fact.read", root)));
        assertFalse(IntegrationTaskRoutes.downstream("engine", new ServiceCall("skill", "skill.execute", root)));
        assertFalse(IntegrationTaskRoutes.downstream("gateway", new ServiceCall("skill", "skill.flow.execute", root)));
        assertFalse(IntegrationTaskRoutes.downstream("engine", new ServiceCall("model", "skill.flow.execute", root)));
        assertFalse(IntegrationTaskRoutes.downstream("engine", new ServiceCall("skill", "skill.flow.execute",
                new ResourceBinding("platform-build", "flow", ROOT_DIGEST))));
        assertTrue(IntegrationTaskRoutes.flowSkillHop("skill.flow.execute", "tool.submit"));
        assertTrue(IntegrationTaskRoutes.flowSkillHop("skill.flow.fact.read", "tool.authority.read"));
        assertFalse(IntegrationTaskRoutes.flowSkillHop("skill.flow.fact.read", "tool.submit"));
        assertFalse(IntegrationTaskRoutes.flowSkillHop("skill.execute", "tool.submit"));
    }

    static ObjectNode publication() {
        return (ObjectNode) Json.read("""
                {"appCode":"flow","type":"FLOW","definition":{"nodes":[
                  {"id":"start","type":"START"},
                  {"id":"lookup","type":"SKILL","args":{"region":"\u0024{start.output.region}"},
                   "skillRef":{"code":"lookup","version":2}},
                  {"id":"branch","type":"CONDITION"},{"id":"end","type":"END"}],
                  "edges":[{"from":"start","to":"lookup"},{"from":"lookup","to":"branch"},{"from":"branch","to":"end"}]},
                 "config":{},"dependencyVersions":{"skillRefs":[{"code":"lookup","version":2,"skillVersionId":17,
                   "sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","enabled":true}],"modelRefs":[]}}
                """);
    }
}
