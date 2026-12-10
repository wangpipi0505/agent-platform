package cn.agentplatform.common;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class PublicationRoleModeTest {
    private RoleGuard guard(String mode, String... roles) {
        return RoleGuard.parse(Json.tree(Map.of("rolesMode", mode, "roles", roles)));
    }

    @Test
    void everyAppAdmissionMustCoverSkillRoles() {
        var both = guard("all", "A", "B");
        var either = guard("any", "A", "B");
        var a = guard("all", "A");
        assertTrue(both.covers(either));
        assertTrue(a.covers(either));
        assertFalse(either.covers(both));
        assertFalse(either.covers(a));
        assertTrue(either.covers(either));
        assertTrue(guard("any", "A").covers(a));
        assertFalse(guard("any", "A", "C").covers(either));
        assertFalse(guard("any").covers(either));
        assertTrue(either.covers(guard("any")));
        assertFalse(a.covers(both));
        assertTrue(both.covers(a));
    }
}
