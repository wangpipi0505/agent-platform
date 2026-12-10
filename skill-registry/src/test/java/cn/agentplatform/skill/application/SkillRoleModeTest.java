package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.skill.domain.SkillRules;
import java.util.*;
import org.junit.jupiter.api.Test;

class SkillRoleModeTest {
    private final Actor operator = actor("OPERATOR");

    private static Actor actor(String... roles) {
        return new Actor("tenant", "user", Set.of(roles), Map.of());
    }

    private static Map<String, Object> guard(String mode) {
        var guard = new HashMap<String, Object>();
        guard.put("roles", List.of("BUILDER", "OPERATOR"));
        if (mode != null) guard.put("rolesMode", mode);
        return guard;
    }

    @Test
    void roleMatrixIncludesLegacyAndAdmin() {
        for (String mode : Arrays.asList(null, "all", "any")) {
            var guard = guard(mode);
            for (Actor subject : List.of(actor(), operator, actor("BUILDER"), actor("ADMIN"),
                    actor("OPERATOR", "BUILDER"))) {
                var roles = subject.roles();
                boolean permitted = roles.contains("ADMIN") || roles.size() == 2
                        || ("any".equals(mode) && !roles.isEmpty());
                if (permitted) assertDoesNotThrow(() -> SkillRules.guard(subject, guard, Map.of()));
                else assertThrows(IllegalArgumentException.class, () -> SkillRules.guard(subject, guard, Map.of()));
            }
        }
    }

    @Test
    void attributesRemainMandatoryAndEmptyGuardStillDenies() {
        var guard = guard("any");
        guard.put("attributes", Map.of("region", List.of()));
        for (Actor subject : List.of(operator, actor("ADMIN")))
            assertThrows(IllegalArgumentException.class, () -> SkillRules.guard(subject, guard, Map.of()));
        guard.put("roles", List.of());
        var scoped = new Actor("tenant", "user", Set.of(), Map.of("region", Set.of("A")));
        assertDoesNotThrow(() -> SkillRules.guard(scoped, guard, Map.of()));
        guard.remove("attributes");
        assertThrows(IllegalArgumentException.class, () -> SkillRules.guard(scoped, guard, Map.of()));
    }

    @Test
    void registrationPreservesAbsenceAndRejectsMalformedModesEvenForAdmin() {
        var catalog = new SkillCatalog(null, null, null, "http://unused", true);
        var body = new HashMap<String, Object>(Map.of("type", "HTTP", "description", "查询",
                "endpoint", "https://example.test/query", "httpMethod", "POST", "timeoutMs", 2000,
                "inputSchema", Map.of("type", "object"), "outputSchema", Map.of("type", "object"),
                "execution", Map.of("readonly", true, "sideEffect", false, "idempotent", true, "cancellable", false)));
        for (String mode : Arrays.asList(null, "all", "any")) {
            var guard = guard(mode);
            guard.put("attributes", Map.of());
            body.put("guard", guard);
            assertEquals(guard, catalog.normalize(body).get("guard"));
        }
        for (Object mode : Arrays.asList(null, "", "ANY", "any ", true, 1, List.of("any"))) {
            var guard = guard(null);
            guard.put("rolesMode", mode);
            body.put("guard", guard);
            assertEquals("INVALID_GUARD", assertThrows(PlatformException.class, () -> catalog.normalize(body)).code());
            assertThrows(IllegalArgumentException.class, () -> SkillRules.guard(actor("ADMIN"), guard, Map.of()));
        }
    }
}
