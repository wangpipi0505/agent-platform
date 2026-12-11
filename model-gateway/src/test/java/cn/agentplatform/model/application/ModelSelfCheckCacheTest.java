package cn.agentplatform.model.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.model.api.ModelController;
import cn.agentplatform.model.infra.ModelStore;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelSelfCheckCacheTest {
    @Test
    void managementSelfCheckAndAuthorizedDetailShareOnlyTheSameTenantSnapshot() {
        var first = new Actor("one", "operator", Set.of("ADMIN"), Map.of());
        var other = new Actor("two", "operator", Set.of("ADMIN"), Map.of());
        var viewer = new Actor("one", "viewer", Set.of("EDITOR"), Map.of());
        var store = mock(ModelStore.class);
        var calls = mock(ModelCalls.class);
        var health = new ModelHealthService(store, calls, 60, 1);
        when(store.entry(eq(7L), any(), eq(false))).thenReturn(Map.of("id", 7L, "providerId", 3L, "modelName", "catalogue"));
        var observation = Map.<String,Object>of("entryId", 7L, "status", "UNHEALTHY", "reason", "configuration unavailable", "checkedAt", "2026-12-11T03:00:00Z");
        when(calls.entryHealth(7L, first)).thenReturn(observation);
        try (var ctx = new AnnotationConfigApplicationContext(); var identity = mockStatic(Actor.class)) {
            ctx.registerBean(ModelStore.class, () -> store);
            ctx.registerBean(ModelCalls.class, () -> calls);
            ctx.registerBean(ModelHealthService.class, () -> health);
            ctx.registerBean(ModelController.class);
            ctx.refresh();
            var controller = ctx.getBean(ModelController.class);
            identity.when(Actor::current).thenReturn(first);
            var response = (ApiResponse<?>) controller.testEntry(7);
            assertThat(response.code()).isEqualTo("OK");
            assertThat(health.detail(first, 7)).containsAllEntriesOf(observation);
            assertThat(health.detail(other, 7)).containsEntry("status", "UNKNOWN").doesNotContainKey("checkedAt");
            identity.when(Actor::current).thenReturn(viewer);
            assertThatThrownBy(() -> controller.testEntry(7)).isInstanceOf(PlatformException.class);
            assertThatThrownBy(() -> health.detail(viewer, 7)).isInstanceOf(PlatformException.class);
            verify(calls).entryHealth(7L, first);
            verifyNoMoreInteractions(calls);
        }
    }
}
