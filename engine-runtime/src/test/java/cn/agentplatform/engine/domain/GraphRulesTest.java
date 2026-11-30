package cn.agentplatform.engine.domain;

import java.util.*;

public class GraphRulesTest {
    @org.junit.jupiter.api.Test
    void pureFlowAllowsOnlyMatchingFrozenPlanDependencies() {
        var declaration = Map.of("code", "sample", "version", 1, "usage", "PLAN");
        var ref = Map.of("code", "sample", "version", 1, "usage", "PLAN", "skillVersionId", 7,
                "sha256", "a".repeat(64), "enabled", true);
        var snapshot = (com.fasterxml.jackson.databind.node.ObjectNode) cn.agentplatform.common.Json.tree(Map.of(
                "type", "FLOW", "definition", Map.of("nodes", List.of(Map.of("type", "START"))),
                "config", Map.of("skillRefs", List.of(declaration)), "dependencyVersions", Map.of("skillRefs", List.of(ref))));
        GraphRules.requirePublishedFlow(snapshot);
        var request = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.at("/config/skillRefs/0");
        request.set("guard", cn.agentplatform.common.Json.tree(Map.of("roles", List.of("different"))));
        org.junit.jupiter.api.Assertions.assertThrows(cn.agentplatform.common.PlatformException.class,
                () -> GraphRules.requirePublishedFlow(snapshot));
        request.remove("guard");
        ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot.at("/dependencyVersions/skillRefs/0")).put("version", 2);
        org.junit.jupiter.api.Assertions.assertThrows(cn.agentplatform.common.PlatformException.class,
                () -> GraphRules.requirePublishedFlow(snapshot));
    }

    @org.junit.jupiter.api.Test
    void invariants() {
        assert GraphRules.join("ANY", List.of("FAILED", "FAILED"), true).equals("FAILED");
        assert GraphRules.join("ANY", List.of("FAILED", "SKIPPED"), true).equals("SKIPPED");
        assert GraphRules.join("ANY", List.of("SUCCEEDED", "RUNNING"), true).equals("READY");
        assert GraphRules.join("ALL", List.of("SUCCEEDED", "SKIPPED"), true).equals("READY");
        assert !GraphRules.exclusive("b", "j", Map.of("b", List.of("j", "k")));
        try {
            GraphRules.validateDag(List.of("a", "b"), Map.of("a", List.of("b"), "b", List.of("a")));
            throw new AssertionError("cycle accepted");
        } catch (IllegalArgumentException expected) {
        }
        System.out.println("6 graph invariants passed");
    }
}
