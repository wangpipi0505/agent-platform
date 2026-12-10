package cn.agentplatform.app.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class AppPublicationRoleModeTest {
    @Test
    void precheckAllowsNarrowerAppButRejectsAnUncoveredAlternative() {
        var port = mock(AppPublicationService.Port.class);
        when(port.skillUrl()).thenReturn("test");
        var guard = Map.of("roles", List.of("BUILDER", "OPERATOR"), "rolesMode", "any");
        when(port.remote("test", "/internal/skills/lookup")).thenReturn(Map.of(
                "versions", List.of(Map.of("versionNo", 1, "status", "PUBLISHED", "guard", guard))));
        var service = new AppPublicationService(port);
        var config = new HashMap<String, Object>();
        config.put("skillRefs", List.of(Map.of("code", "lookup", "version", 1)));
        config.put("guard", Map.of("roles", List.of("OPERATOR")));
        assertDoesNotThrow(() -> service.referenceChecks(config, Map.of(), true));
        config.put("guard", guard);
        assertDoesNotThrow(() -> service.referenceChecks(config, Map.of(), true));
        config.put("guard", Map.of("roles", List.of("BUILDER", "OPERATOR", "VIEWER"), "rolesMode", "any"));
        assertThrows(IllegalArgumentException.class, () -> service.referenceChecks(config, Map.of(), true));
    }
}
