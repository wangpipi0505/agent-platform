package cn.agentplatform.app.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AppBuiltinSkillsTest {
    private static final String SHA1 = "a".repeat(64);
    private static final String SHA2 = "b".repeat(64);

    @Test
    void rejectsClientClaimsAndKeepsTheLegacyCandidateShape() {
        assertThatThrownBy(() -> AppBuiltinSkills.rejectClientFields(Map.of("config",
                Map.of("builtinSkillRefs", List.of())))).isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> AppBuiltinSkills.rejectClientFields(Map.of("builtinOrigins", List.of())))
                .isInstanceOf(PlatformException.class);
        assertThat(AppService.candidate(Map.of("code", "ordinary", "config", Map.of())))
                .doesNotContainKey("builtinOrigins");
    }

    @Test
    void directoryUpgradeKeepsAnAppDisableAndChangesTheCandidateDigest() {
        var first = AppBuiltinSkills.refresh(Map.of(), Map.of(), directory(1, true));
        var stopped = AppBuiltinSkills.change(first, "document", "disable", "reason", "editor", 2, true);
        var upgraded = AppBuiltinSkills.refresh(stopped, Map.of("systemPrompt", "new"), directory(2, true));
        var ref = AppBuiltinSkills.refs(upgraded).getFirst();
        assertThat(ref).containsEntry("version", 2).containsEntry("sha256", SHA2)
                .containsEntry("disabledReason", "reason").containsEntry("disabledBy", "editor")
                .containsEntry("disabledDraftRev", 2L);
        assertThat(Json.tree(AppService.candidate(Map.of("code", "pilot", "config", upgraded)))
                .at("/builtinOrigins/0/state").asText()).isEqualTo("DISABLED");
        assertThat(AppService.sha(Map.of("code", "pilot", "config", upgraded)))
                .isNotEqualTo(AppService.sha(Map.of("code", "pilot", "config", stopped)));
        assertThatThrownBy(() -> AppBuiltinSkills.change(
                AppBuiltinSkills.refresh(stopped, Map.of(), directory(2, false)),
                "document", "enable", "reason", "editor", 3, false))
                .isInstanceOfSatisfying(PlatformException.class,
                        failure -> assertThat(failure.code()).isEqualTo("BUILTIN_SKILL_PLATFORM_DISABLED"));
    }

    @Test
    void exactVersionConflictDoesNotDependOnRemoteResolution() {
        var config = AppBuiltinSkills.refresh(Map.of(), Map.of("skillRefs",
                List.of(Map.of("code", "document", "version", 2))), directory(1, true));
        assertThatThrownBy(() -> AppBuiltinSkills.checkVersions(config, Map.of()))
                .isInstanceOfSatisfying(PlatformException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SKILL_VERSION_CONFLICT"));
    }

    @Test
    void publishedPinsUnifyBuiltinPackageAndNodeOriginsAndCheckThePackageDigest() {
        var port = mock(AppPublicationService.Port.class);
        when(port.skillUrl()).thenReturn("skill");
        when(port.remote("skill", "/internal/skills/document")).thenReturn(Map.of(
                "status", "PUBLISHED", "versions", List.of(
                        Map.of("versionNo", 1, "skillVersionId", 51, "sha256", SHA1, "status", "PUBLISHED"))));
        var publication = new AppPublicationService(port);
        var nodeRef = Map.<String, Object>of("code", "document", "version", 1);
        var definition = Map.<String, Object>of("nodes",
                List.of(Map.of("id", "read_node", "type", "SKILL", "skillRef", nodeRef)));
        var nodeOnly = publication.publicationSkills(Map.of("config",
                AppBuiltinSkills.refresh(Map.of(), Map.of(), directory(1, true)), "definition", definition));
        assertThat(nodeOnly.getFirst()).containsEntry("applicationVisible", false);
        var triple = publication.publicationSkills(Map.of("config", packageConfig(nodeRef, SHA1), "definition", definition));
        assertThat(triple).hasSize(1);
        assertThat(triple.getFirst()).containsEntry("applicationVisible", true);
        assertThat(Json.tree(triple.getFirst().get("origins")).findValuesAsText("kind"))
                .containsExactly("CAPABILITY_PACKAGE", "FLOW_NODE", "BUILTIN");
        assertThatThrownBy(() -> publication.publicationSkills(Map.of(
                "config", packageConfig(nodeRef, SHA2), "definition", definition)))
                .isInstanceOfSatisfying(PlatformException.class,
                        failure -> assertThat(failure.code()).isEqualTo("SKILL_VERSION_CONFLICT"));
    }

    @Test
    void builtinOnlyReferenceUsesPublishedRegistryMetadataWithoutPlanDeclaration() {
        var port = mock(AppPublicationService.Port.class);
        when(port.skillUrl()).thenReturn("skill");
        when(port.remote("skill", "/internal/skills/document?version=1&requireRegistered=true&view=publication"))
                .thenReturn(Map.of("code", "document", "versionNo", 1, "skillVersionId", 51,
                        "sha256", SHA1, "status", "PUBLISHED", "registered", true));
        var config = AppBuiltinSkills.refresh(Map.of(), Map.of(), directory(1, true));
        var publication = new AppPublicationService(port);
        publication.referenceChecks(config, Map.of(), true);
        assertThat(publication.publicationSkills(Map.of("config", config, "definition", Map.of()))).singleElement()
                .satisfies(pin -> assertThat(pin).containsEntry("skillVersionId", 51L).containsEntry("sha256", SHA1));
    }

    private static Map<String, Object> packageConfig(Map<String, Object> ref, String sha) {
        var tool = Map.of("skillCode", "document", "version", 1, "skillVersionId", 51, "sha256", sha);
        return AppBuiltinSkills.refresh(Map.of(), Map.of("skillRefs", List.of(ref), "capabilityPackages",
                List.of(Map.of("packageId", "platform-docs", "version", "1", "bindings", List.of(tool)))), directory(1, true));
    }

    private static List<Map<String, Object>> directory(int version, boolean enabled) {
        return AppBuiltinSkills.directory("pilot", Map.of("appCode", "pilot", "entries", List.of(
                Map.of("skillCode", "document", "skillVersion", version, "skillVersionId", 50 + version,
                        "skillSha256", version == 1 ? SHA1 : SHA2, "displayOrder", 0,
                        "revision", version, "enabled", enabled))));
    }
}
