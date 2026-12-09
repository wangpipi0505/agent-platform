package cn.agentplatform.skill.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/** V321 双轨补全（台账 v1.211）：GUIDE 执行单元——注册表分发可达性与正文投影。 */
class GuideExecutionAdapterTest {

    private final SkillAdapters host =
            new SkillAdapters(mock(ArtifactStore.class), mock(AlgorithmAdapter.class));
    private final GuideExecutionAdapter adapter = new GuideExecutionAdapter();

    @Test
    void 注册表按契约type分发到GUIDE单元() {
        var registry = new AdapterRegistry(List.of());
        registry.register(adapter);
        assertThat(registry.isSupportedCombination("GUIDE", "SYNC")).isTrue();
        assertThat(registry.dispatch(Map.of("type", "GUIDE", "content", "# 指南"))).isSameAs(adapter);
        // 未带 type 的旧形状 GUIDE 契约仍不可分发（保证旧草稿必须升版重存，不会被静默放行）
        assertThat(registry.find(Map.of("content", "# 指南"))).isNull();
    }

    @Test
    void invoke投影契约正文为text结构() throws Exception {
        var raw =
                adapter.invoke(
                        host,
                        Map.of("type", "GUIDE", "name", "构建指南·技能注册", "content", "# 技能注册指南\n正文"),
                        Map.of(),
                        "key",
                        1L,
                        true,
                        "run-1",
                        1L);
        JsonNode node = Json.read(Json.write(raw.structured()), JsonNode.class);
        assertThat(node.get("text").asText()).contains("技能注册指南");
        assertThat(node.get("guide").asText()).isEqualTo("构建指南·技能注册");
    }

    @Test
    void 缺正文拒绝执行() {
        assertThatThrownBy(
                        () ->
                                adapter.invoke(
                                        host, Map.of("type", "GUIDE"), Map.of(), "key", 1L, true, "run-1", 1L))
                .isInstanceOf(SkillAdapters.Failure.class)
                .hasMessageContaining("content");
    }
}
