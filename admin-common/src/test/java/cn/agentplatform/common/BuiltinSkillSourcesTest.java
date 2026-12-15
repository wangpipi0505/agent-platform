package cn.agentplatform.common;

import static cn.agentplatform.common.BuiltinSkillSources.Kind.*;
import static cn.agentplatform.common.BuiltinSkillSources.Visibility.APPLICATION;
import static cn.agentplatform.common.BuiltinSkillSources.Visibility.NODE_ONLY;
import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.BuiltinSkillSources.AppDisable;
import cn.agentplatform.common.BuiltinSkillSources.Contribution;
import cn.agentplatform.common.BuiltinSkillSources.Kind;
import cn.agentplatform.common.BuiltinSkillSources.Origin;
import cn.agentplatform.common.BuiltinSkillSources.Pin;
import cn.agentplatform.common.BuiltinSkillSources.Visibility;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

class BuiltinSkillSourcesTest {
    private static final String CODE = "doc_tool";
    private static final Pin V1 = new Pin(CODE, 1, 11, "b".repeat(64));
    private static final Pin V2 = new Pin(CODE, 2, 12, "c".repeat(64));

    @Test
    void combinesExactVersionWithAllThreeIndependentOrigins() {
        var chosen = contribution(V1, APP_SELECTED, APPLICATION, "app-draft");
        var bundled = new Contribution(V1, new Origin(CAPABILITY_PACKAGE, APPLICATION,
                Json.object().put("packageCode", "platform-docs").put("packageVersion", 3).put("toolId", "doc-write"),
                null));
        var builtin = contribution(V1, BUILTIN, APPLICATION, "pilot-directory");
        var effective = BuiltinSkillSources.merge(List.of(chosen, bundled, builtin, bundled)).getFirst();
        assertEquals(V1, effective.pin());
        assertEquals(List.of(APP_SELECTED, CAPABILITY_PACKAGE, BUILTIN),
                effective.origins().stream().map(Origin::kind).toList());
        assertEquals(3, effective.origins().get(1).provenance().path("packageVersion").asInt());
        assertTrue(effective.active());
        assertTrue(effective.applicationVisible());
        effective.origins().get(1).provenance().put("packageVersion", 999);
        assertEquals(3, effective.origins().get(1).provenance().path("packageVersion").asInt());
    }

    @Test
    void refusesDifferentVersionIdOrDigestWithoutDroppingSources() {
        var original = contribution(V1, BUILTIN, APPLICATION, "pilot-directory");
        for (var conflicting : List.of(V2, new Pin(CODE, 1, 99, V1.skillSha256()),
                new Pin(CODE, 1, V1.skillVersionId(), V2.skillSha256()))) {
            var rejected = assertThrows(PlatformException.class, () -> BuiltinSkillSources.merge(
                    List.of(original, contribution(conflicting, CAPABILITY_PACKAGE, APPLICATION, "package"))));
            assertEquals("SKILL_VERSION_CONFLICT", rejected.code());
        }
    }

    @Test
    void nodeClaimControlsBuiltinExposureButDoesNotEraseAnExplicitApplicationChoice() {
        var node = contribution(V1, FLOW_NODE, NODE_ONLY, "node-a");
        var builtin = contribution(V1, BUILTIN, APPLICATION, "pilot-directory");
        var graphOnly = BuiltinSkillSources.merge(List.of(builtin, node)).getFirst();
        assertTrue(graphOnly.active());
        assertFalse(graphOnly.applicationVisible());
        assertEquals(List.of(BUILTIN, FLOW_NODE), graphOnly.origins().stream().map(Origin::kind).toList());
        assertTrue(BuiltinSkillSources.merge(List.of(builtin, node,
                contribution(V1, APP_SELECTED, APPLICATION, "app-draft"))).getFirst().applicationVisible());
    }

    @Test
    void appDisableLeavesImmutableTraceAndEmergencyUsesOnlyFrozenBuiltinOrigins() {
        var disabled = new Contribution(V1, new Origin(BUILTIN, APPLICATION, Json.object().put("ref", "pilot"),
                new AppDisable("不向此应用推荐", "operator", 42)));
        var frozen = BuiltinSkillSources.merge(List.of(disabled));
        assertFalse(frozen.getFirst().active());
        assertEquals(42, frozen.getFirst().origins().getFirst().appDisable().draftRevision());
        var chosen = contribution(V1, APP_SELECTED, APPLICATION, "app-draft");
        assertTrue(BuiltinSkillSources.merge(List.of(disabled, chosen)).getFirst().applicationVisible());

        var old = BuiltinSkillSources.merge(List.of(contribution(V1, BUILTIN, APPLICATION, "old release")));
        assertEquals(List.of(CODE), BuiltinSkillSources.emergencyBlocked(old, Set.of(CODE)));
        assertTrue(BuiltinSkillSources.emergencyBlocked(old, Set.of()).isEmpty());
        assertEquals(V1, old.getFirst().pin());
        var legacy = BuiltinSkillSources.merge(List.of(chosen));
        assertEquals(List.of(APP_SELECTED), legacy.getFirst().origins().stream().map(Origin::kind).toList());
        assertTrue(BuiltinSkillSources.emergencyBlocked(legacy, Set.of(CODE)).isEmpty());
        assertTrue(BuiltinSkillSources.merge(List.of()).isEmpty());
    }

    @Test
    void duplicateBuiltinCannotEraseAnAppDisable() {
        var original = new Contribution(V1, new Origin(BUILTIN, APPLICATION, Json.object().put("ref", "pilot"),
                new AppDisable("本应用暂缓", "operator", 42)));
        assertEquals(1, BuiltinSkillSources.merge(List.of(original, original)).getFirst().origins().size());
        var contradictory = contribution(V1, BUILTIN, APPLICATION, "pilot");
        assertEquals("BUILTIN_SOURCE_CONFLICT", assertThrows(PlatformException.class,
                () -> BuiltinSkillSources.merge(List.of(original, contradictory))).code());
    }

    @Test
    void keepsDisabledSourceEvidenceWithoutOpeningAnApplicationRoute() {
        var disabled = new Contribution(V1, new Origin(APP_SELECTED, APPLICATION,
                Json.object().put("ref", "author-selected").put("enabled", false), null));
        var selected = BuiltinSkillSources.merge(List.of(disabled)).getFirst();
        assertFalse(selected.active());
        assertFalse(selected.applicationVisible());
        assertEquals(1, selected.origins().size());
        assertFalse(selected.origins().getFirst().enabled());
        var builtin = contribution(V1, BUILTIN, APPLICATION, "pilot-directory");
        var node = new Contribution(V1, new Origin(FLOW_NODE, NODE_ONLY,
                Json.object().put("nodeId", "node-a").put("enabled", false), null));
        assertFalse(BuiltinSkillSources.merge(List.of(builtin, node, disabled)).getFirst().applicationVisible());
        assertThrows(PlatformException.class, () -> new Origin(APP_SELECTED, APPLICATION,
                Json.object().put("ref", "legacy").put("enabled", "false"), null));
    }

    private static Contribution contribution(Pin pin, Kind kind, Visibility visibility, String reference) {
        return new Contribution(pin, new Origin(kind, visibility, Json.object().put("ref", reference), null));
    }
}
