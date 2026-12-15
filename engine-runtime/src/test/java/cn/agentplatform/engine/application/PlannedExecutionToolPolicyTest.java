package cn.agentplatform.engine.application;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PlannedExecutionToolPolicyTest {
    @Test
    void anExactToolPolicyCanRunTheSameFrozenSkillOnly() {
        String approved = "skill:doc_docx_read@2#" + "a".repeat(64);
        var policy = Set.of(approved);
        assertThat(PlannedExecution.permitsSkill(policy, approved)).isTrue();
        assertThat(PlannedExecution.permitsSkill(policy, "skill:doc_docx_read@1#" + "a".repeat(64))).isFalse();
        assertThat(PlannedExecution.permitsSkill(policy, "skill:doc_docx_read@2#" + "b".repeat(64))).isFalse();
        assertThat(PlannedExecution.permitsSkill(Set.of("doc_docx_read"), approved)).isTrue();
        assertThat(PlannedExecution.permitsSkill(Set.of(), approved)).isFalse();
        assertThat(PlannedExecution.permitsSkill(null, approved)).isTrue();
    }
}
