package cn.agentplatform.engine.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.engine.infra.RuntimeClients;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ResourceManifestTest {
    private static final Actor BUILDER = new Actor("tenant", "builder", Set.of("BUILDER"), Map.of());
    private static final Actor USER = new Actor("tenant", "user", Set.of("USER"), Map.of());
    private static final String DIGEST = Digest.sha256("current configuration release");
    private static final String CANDIDATE = Digest.sha256("published candidate");
    private static final String APP = "with-no-session";

    private final AtomicBoolean reachable = new AtomicBoolean(true);
    private final RuntimeClients clients = new RuntimeClients() {
        @Override
        public JsonNode get(String service, String path, Actor actor) {
            assertEquals("app", service);
            assertTrue(path.startsWith("/internal/apps/" + APP + "/deploy-resource-snapshot?"));
            if (!reachable.get()) throw new PlatformException(503, "APP_PUBLISHED_UNAVAILABLE", "upstream down");
            if (!path.contains(DIGEST)) throw new PlatformException(404, "CONFIG_RELEASE_NOT_FOUND", "unknown");
            return response();
        }

        @Override
        public JsonNode post(String service, String path, Object body, Actor actor) {
            assertEquals("/internal/deploy/resources/check", path);
            var entries = Json.mapper().createArrayNode();
            for (var ref : Json.tree(body).path("resources")) {
                String kind = ref.path("kind").asText();
                String status = resourceStatuses.getOrDefault(kind, "OK");
                entries.addObject().put("kind", kind).put("ref", ref.path("ref").asText())
                        .put("status", status).put("stage", "ADMISSION").put("reasonCode", kind + "_" + status);
            }
            return Json.tree(Map.of("resources", entries));
        }
    };
    private Map<String, String> resourceStatuses = Map.of();

    private ResourceManifestService service() {
        return new ResourceManifestService(clients, mock(RuntimeStartupReadiness.class), "staging");
    }

    @Test
    void releaseDigestIsRequiredAndUnknownReleaseIsNotAnEmptySuccess() {
        var manifest = service();
        assertEquals(400, assertThrows(PlatformException.class,
                () -> manifest.manifest(APP, null, null, BUILDER)).status());
        var unknown = assertThrows(PlatformException.class,
                () -> manifest.manifest(APP, Digest.sha256("missing-release"), null, BUILDER));
        assertEquals(404, unknown.status());
        assertEquals("CONFIG_RELEASE_NOT_FOUND", unknown.code());
    }

    @Test
    void manifestUsesTheFixedReleaseWithoutAHistoricalSession() {
        var out = service().manifest(APP, DIGEST, null, BUILDER);
        assertEquals("release-1", out.get("configReleaseId"));
        assertEquals(DIGEST, out.get("releaseDigest"));
        assertEquals("staging", out.get("environment"));
        assertEquals(true, out.get("loadable"));
        assertTrue(Json.tree(out.get("resources")).toString().contains("provider/model"));
    }

    @Test
    void snapshotOutageIs503AndUserGetsRoleDenial() {
        var service = service();
        reachable.set(false);
        var forbidden = assertThrows(PlatformException.class, () -> service.manifest(APP, DIGEST, null, USER));
        assertEquals("RESOURCE_MANIFEST_FORBIDDEN", forbidden.code());
        var unavailable = assertThrows(PlatformException.class, () -> service.manifest(APP, DIGEST, null, BUILDER));
        assertEquals(503, unavailable.status());
        assertEquals("RUN_CONFIG_UNAVAILABLE", unavailable.code());
    }

    @Test
    void failedResourcesReturn422WithExactObjectAndStage() {
        var published = Json.tree(Map.of("configReleaseId", "release-1", "releaseDigest", DIGEST,
                "versionNo", 3, "candidateSha256", CANDIDATE));
        var service = service();
        for (var failure : Map.of("MODEL", "CONNECTION_FAILED", "PLUGIN", "DISABLED",
                "SKILL", "NO_AUTH").entrySet()) {
            resourceStatuses = Map.of(failure.getKey(), failure.getValue());
            assertEquals(false, service.manifest(APP, DIGEST, "staging", BUILDER).get("loadable"));
            var rejected = assertThrows(ResourceManifestService.ResourceRejected.class,
                    () -> service.requireAdmission(APP, null, BUILDER, null, published));
            assertEquals(422, rejected.status());
            assertEquals(1, rejected.resources().size());
            assertEquals(failure.getKey(), rejected.resources().getFirst().kind());
            assertEquals(failure.getValue(), rejected.resources().getFirst().status());
            assertEquals("ADMISSION", rejected.resources().getFirst().stage());
        }
        resourceStatuses = Map.of();
        assertEquals("release-1", service.requireAdmission(APP, null, BUILDER, null, published).releaseId());
    }

    private static JsonNode response() {
        var manifest = Json.read("""
                {"model":{"defaultBinding":{"providerCode":"provider","modelName":"model"}},
                 "skills":{"toolGrants":[{"skillCode":"lookup","version":1}]},
                 "plugins":[{"pluginCode":"package","version":"1.0","capabilities":["SKILL:lookup"]}],
                 "contextPolicy":{"maxTurns":5,"contextBudget":3000}}
                """);
        var out = Json.object();
        out.put("appCode", APP).put("configReleaseId", "release-1").put("releaseDigest", DIGEST)
                .put("environment", "staging").put("appVersion", 3).put("candidateSha256", CANDIDATE)
                .put("manifestRevision", 2).put("manifestDigest", Digest.sha256(Json.canonical(manifest)));
        out.set("manifest", manifest);
        out.set("modelReferences", Json.tree(List.of()));
        out.set("appResourceChecks", Json.tree(List.of()));
        out.set("environmentBindingRevs", Json.tree(List.of(Map.of("kind", "integration-profile",
                "profileId", "profile", "profileRev", 1, "environment", "staging"))));
        return out;
    }
}
