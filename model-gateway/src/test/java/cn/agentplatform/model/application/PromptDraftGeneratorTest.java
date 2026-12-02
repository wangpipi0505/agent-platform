package cn.agentplatform.model.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.model.infra.ModelStore;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PromptDraftGeneratorTest {
    private final ModelStore store = mock(ModelStore.class);
    private final ModelCalls calls = mock(ModelCalls.class);
    private final Actor actor = new Actor("t", "builder", Set.of(), Map.of());

    @Test
    void usesTheConfiguredModelAndOnlySendsPublicDescriptionAsUserData() {
        when(store.entry(7, actor, false)).thenReturn(Map.of("maxOutputTokens", 1100));
        when(calls.callPromptDraft(any(), eq(actor))).thenReturn(Map.of("text",
                "{\"name\":\"设备报修助手\",\"content\":\"核对设备编号并说明下一步。\"}"));
        var generator = new PromptDraftGenerator(store, calls, 7);
        assertThat(generator.generate("设备报修软件负责登记故障和查询进度", "public", actor).content())
                .isEqualTo("核对设备编号并说明下一步。");
        var request = ArgumentCaptor.forClass(JsonNode.class);
        verify(calls).callPromptDraft(request.capture(), eq(actor));
        var input = request.getValue();
        assertThat(input.path("modelEntryId").asLong()).isEqualTo(7);
        assertThat(input.path("requiredLabels").get(0).asText()).isEqualTo("public");
        assertThat(input.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(input.path("messages").get(1).path("content").asText())
                .isEqualTo("设备报修软件负责登记故障和查询进度");
        assertThat(input.path("toolDefinitions").isMissingNode()).isTrue();
        assertThat(input.path("params").path("maxOutputTokens").asInt()).isEqualTo(1100);
    }

    @Test
    void limitsReasoningAndDraftOutputToABoundedBudgetWithinTheConfiguredEntry() {
        when(store.entry(7, actor, false)).thenReturn(Map.of("maxOutputTokens", 100000));
        when(calls.callPromptDraft(any(), eq(actor))).thenReturn(Map.of("text",
                "{\"name\":\"摘要助手\",\"content\":\"根据材料概括要点。\"}"));
        new PromptDraftGenerator(store, calls, 7).generate("材料摘要", "public", actor);
        var request = ArgumentCaptor.forClass(JsonNode.class);
        verify(calls).callPromptDraft(request.capture(), eq(actor));
        assertThat(request.getValue().path("params").path("maxOutputTokens").asInt()).isEqualTo(8192);
    }

    @Test
    void doesNotCallModelForMissingPublicClassificationOrAnUnconfiguredEntry() {
        var generator = new PromptDraftGenerator(store, calls, 7);
        assertThatThrownBy(() -> generator.generate("内部设备报修记录", "", actor))
                .isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> generator.generate(" ", "public", actor))
                .isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> new PromptDraftGenerator(store, calls, 0).generate("设备报修软件", "public", actor))
                .isInstanceOf(PlatformException.class);
        verifyNoInteractions(store, calls);
    }

    @Test
    void validatesTheDraftAndAllowsAnOuterJsonFence() {
        assertThat(PromptDraftGenerator.parse(" ```json\n{\"name\":\"摘要\",\"content\":\"提取重点。\"}\n``` ").name())
                .isEqualTo("摘要");
        for (String value : new String[]{"", "null", "{\"name\":\"x\",\"content\":\" \"}", "{\"name\":\"x\",\"content\":\"y\",\"extra\":true}"}) {
            assertThatThrownBy(() -> PromptDraftGenerator.parse(value)).isInstanceOf(PlatformException.class);
        }
    }
}
