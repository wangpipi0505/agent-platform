package cn.agentplatform.app.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PublicationPluginPinsTest {
    private static final String SHA = "a".repeat(64);
    private static final String BASE = "http://127.0.0.1:18083";
    private static final String CODE = "doc_docx_read";
    private static final Map<String, Object> CAPABILITY = Map.of("type", "SKILL", "ref", CODE + "@2");
    private static final Map<String, Object> EXACT = Map.of("type", "SKILL", "ref", CODE + "@2", "digest", SHA);
    private static final Map<String, Object> DECLARATION = Map.of("pluginCode", "platform-docs", "version", "1.0.0",
            "capabilities", List.of("SKILL:" + CODE + "@2"));

    @Test
    void theCommitUsesTheSameExactResolvedPluginAndSkill() {
        var port = mock(AppPublicationService.Port.class);
        when(port.skillUrl()).thenReturn(BASE);
        when(port.remotePost(BASE, PublicationPluginPins.PATH, request(CAPABILITY, false))).thenReturn(reply(SHA));
        var pins = PublicationPluginPins.resolve("project", List.of(DECLARATION),
                List.of(Map.of("code", CODE, "version", 2)), port);
        var checks = Json.write(List.of(Map.of("group", PublicationPluginPins.CHECK, PublicationPluginPins.SNAPSHOT, pins)));
        assertThat(Json.canonical(PublicationPluginPins.frozen(checks))).isEqualTo(Json.canonical(pins));
        when(port.remotePost(BASE, PublicationPluginPins.PATH, request(EXACT, true)))
                .thenReturn(reply(SHA), reply("b".repeat(64)));
        PublicationPluginPins.recheck("project", pins, port);
        assertThatThrownBy(() -> PublicationPluginPins.recheck("project", pins, port))
                .isInstanceOf(PlatformException.class);
    }

    @Test
    void aManifestCannotSilentlySelectAnUnconfiguredSkillVersion() {
        var port = mock(AppPublicationService.Port.class);
        assertThatThrownBy(() -> PublicationPluginPins.resolve("project", List.of(DECLARATION),
                List.of(Map.of("code", CODE, "version", 1)), port)).isInstanceOf(PlatformException.class);
        verifyNoInteractions(port);
    }

    @Test
    void onlyExplicitVersionedToolPluginsAndTheDocumentPackageUseTheNewResolutionPath() {
        var old = Map.of("pluginCode", "old-plugin", "version", "1.0.0", "capabilities", List.of("MCP_CONNECTION:legacy"));
        var invalidDoc = Map.of("pluginCode", "platform-docs", "version", "1.0.0", "capabilities", List.of("SKILL:" + CODE));
        assertThat(PublicationPluginPins.managed(List.of(old, invalidDoc))).containsExactly(invalidDoc);
    }

    private static Map<String, Object> request(Map<String, Object> cap, boolean exact) {
        return Map.of("appCode", "project", "plugins", List.of(exact
                ? Map.of("pluginCode", "platform-docs", "version", "1.0.0", "pluginVersionId", 4,
                        "manifestDigest", SHA, "capabilities", List.of(cap))
                : Map.of("pluginCode", "platform-docs", "version", "1.0.0", "capabilities", List.of(cap))));
    }

    private static Map<String, Object> reply(String digest) {
        return Map.of("appCode", "project", "plugins", List.of(Map.of("pluginCode", "platform-docs",
                "version", "1.0.0", "pluginVersionId", 4, "manifestDigest", SHA, "source", Map.of("packageSha256", SHA),
                "capabilities", List.of(Map.of("type", "SKILL", "ref", CODE + "@2", "digest", digest,
                        "skillCode", CODE, "skillVersion", 2, "skillVersionId", 23)))));
    }
}
