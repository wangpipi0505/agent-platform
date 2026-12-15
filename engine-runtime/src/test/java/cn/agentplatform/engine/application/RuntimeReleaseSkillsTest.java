package cn.agentplatform.engine.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.engine.infra.RuntimeClients;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RuntimeReleaseSkillsTest {
    private static final String DIGEST = "a".repeat(64);

    @Test
    void historicalReleasesWithoutNewPinsRequireNoDirectoryToRun() {
        var clients = mock(RuntimeClients.class);
        RuntimeReleaseSkills.requireAdmission(clients, null, "project", Json.tree(Map.of("config", Map.of())));
        verifyNoInteractions(clients);
    }

    @Test
    void anotherPublishedDirectoryVersionDoesNotReplaceTheFrozenToolAndEmergencyDisableStillBlocks() {
        var clients = mock(RuntimeClients.class);
        var tool = Map.of("code", "doc_docx_read", "version", 1, "skillVersionId", 31, "sha256", DIGEST,
                "origins", List.of(Map.of("kind", "BUILTIN", "visibility", "APPLICATION", "source",
                        Map.of("code", "doc_docx_read", "directoryRevision", 1, "enabled", true))));
        var snapshot = Json.tree(Map.of("dependencyVersions", Map.of("skillRefs", List.of(tool))));
        when(clients.builtinDirectory(null, "project")).thenReturn(directory(true), directory(false));
        RuntimeReleaseSkills.requireAdmission(clients, null, "project", snapshot);
        assertThatThrownBy(() -> RuntimeReleaseSkills.requireAdmission(clients, null, "project", snapshot))
                .isInstanceOfSatisfying(PlatformException.class, failure ->
                        org.assertj.core.api.Assertions.assertThat(failure.code()).isEqualTo("BUILTIN_SKILL_PLATFORM_DISABLED"));
    }

    @Test
    void aRevocationStopsNewDispatchAndAnUnrelatedSkillDoesNotReadPluginGrants() {
        var clients = mock(RuntimeClients.class);
        var cap = Map.of("type", "SKILL", "ref", "doc_docx_read@1", "digest", DIGEST,
                "skillCode", "doc_docx_read", "skillVersion", 1, "skillVersionId", 31);
        var pin = Map.of("pluginCode", "platform-docs", "version", "1.0.0", "pluginVersionId", 41,
                "manifestDigest", DIGEST, "capabilities", List.of(cap));
        var snapshot = Json.tree(Map.of("resolvedPlugins", List.of(pin)));
        RuntimeReleaseSkills.requireTool(clients, null, "project", snapshot, "another_tool", 32);
        assertThatThrownBy(() -> RuntimeReleaseSkills.requireTool(clients, null, "project", snapshot, "doc_docx_read", 32))
                .isInstanceOf(PlatformException.class);
        verifyNoInteractions(clients);
        when(clients.resolveReleasePlugins(isNull(), any())).thenReturn(Json.tree(Map.of("appCode", "project", "plugins", List.of(pin))))
                .thenThrow(new PlatformException(403, "REVOKED", "fixture"));
        RuntimeReleaseSkills.requireTool(clients, null, "project", snapshot, "doc_docx_read", 31);
        assertThatThrownBy(() -> RuntimeReleaseSkills.requireTool(clients, null, "project", snapshot, "doc_docx_read", 31))
                .isInstanceOfSatisfying(PlatformException.class, failure ->
                        org.assertj.core.api.Assertions.assertThat(failure.code()).isEqualTo("PLUGIN_TOOL_NOT_AUTHORIZED"));
    }

    private static com.fasterxml.jackson.databind.JsonNode directory(boolean enabled) {
        return Json.tree(Map.of("appCode", "project", "entries", List.of(Map.of("skillCode", "doc_docx_read",
                "enabled", enabled, "skillVersion", 2, "skillVersionId", 40))));
    }
}
