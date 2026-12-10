package cn.agentplatform.engine.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ReplayRoleModeTest {
    @Test
    void replayChecksFrozenSkillAndAppModes() {
        var actor = new Actor("tenant", "operator", Set.of("OPERATOR"), Map.of());
        var guard = Json.object();
        guard.putArray("roles").add("BUILDER").add("OPERATOR");
        for (boolean skill : List.of(false, true)) {
            guard.remove("rolesMode");
            assertThrows(PlatformException.class, () -> ReplayScope.permissions(guard, actor, skill));
            guard.put("rolesMode", "any");
            assertDoesNotThrow(() -> ReplayScope.permissions(guard, actor, skill));
        }
    }
}
