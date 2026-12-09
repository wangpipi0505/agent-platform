package cn.agentplatform.engine.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.DeployResourceRoutes;
import cn.agentplatform.common.authority.HttpCurrentAuthorityClient.RetainedAuthorization;
import cn.agentplatform.common.authority.PortalRuntimeRoutes;
import cn.agentplatform.engine.infra.RuntimeClients;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class ResourceManifestService {
    private static final Set<String> STATES = Set.of("OK", "MISSING", "DISABLED", "NO_AUTH", "CONNECTION_FAILED");
    private static final Set<String> DIAGNOSTIC_ROLES = Set.of("BUILDER", "OPERATOR", "ADMIN");
    private final RuntimeClients clients;
    private final RuntimeStartupReadiness startup;
    private final String environment;

    public ResourceManifestService(RuntimeClients clients, RuntimeStartupReadiness startup,
            @Value("${agent.integration.environment:production}") String environment) {
        if (!environment.matches("[a-z][a-z0-9-]{0,31}"))
            throw new IllegalArgumentException("Invalid integration environment");
        this.clients = clients;
        this.startup = startup;
        this.environment = environment;
    }

    public record ResourceEntry(String kind, String ref, String status, String stage, String reasonCode) {}

    public static final class ResourceRejected extends PlatformException {
        private final List<ResourceEntry> resources;

        ResourceRejected(List<ResourceEntry> resources) {
            this(422, "RESOURCE_NOT_LOADABLE", "配置发布所需资源不可装载", resources);
        }

        ResourceRejected(int status, String code, String message, List<ResourceEntry> resources) {
            super(status, code, message);
            this.resources = List.copyOf(resources);
        }

        public List<ResourceEntry> resources() {
            return resources;
        }
    }

    public String environment() {
        return environment;
    }

    public Map<String, Object> manifest(String code, String digest, String environment, Actor actor) {
        return manifest(code, digest, environment, actor, actor);
    }

    public Map<String, Object> manifest(String code, String digest, String requestedEnvironment,
            Actor scoped, Actor identity) {
        if (scoped.roles().stream().noneMatch(DIAGNOSTIC_ROLES::contains))
            throw new PlatformException(403, "RESOURCE_MANIFEST_FORBIDDEN", "当前工作区角色无权读取资源清单");
        if (digest == null || !digest.matches("[a-f0-9]{64}"))
            throw new PlatformException(400, "INVALID_INPUT", "请提供有效的 releaseDigest");
        if (requestedEnvironment != null) DeployResourceRoutes.requireEnvironment(identity, requestedEnvironment);
        RetainedAuthorization retained = clients.iamEnabled()
                ? AuthorityContext.requireInitialFor(identity, PortalRuntimeRoutes.resourceManifestResource(code)) : null;
        var snapshot = snapshot(code, null, digest, requestedEnvironment, false, identity, retained);
        var loaded = collect(snapshot, identity, retained);
        var levels = startup.current();
        return Map.of("appCode", code,
                "configReleaseId", snapshot.path("configReleaseId").textValue(),
                "releaseDigest", snapshot.path("releaseDigest").textValue(),
                "environment", snapshot.path("environment").textValue(),
                "levels", Map.of("startup", levels, "admission", failed(loaded).isEmpty() ? "OK" : "FAILED"),
                "resources", loaded, "loadable", failed(loaded).isEmpty() && failed(levels).isEmpty());
    }

    public RunService.ConfigReference requireTaskAdmission(String code, JsonNode request, Actor actor) {
        JsonNode published = clients.publishedForRuntime(code, actor, environment);
        return requireAdmission(code, request, actor, retained(actor), published);
    }

    RunService.ConfigReference requirePinnedAdmission(String code, Actor actor,
            JsonNode published, RunService.ConfigReference pinned) {
        if (pinned == null)
            throw new PlatformException(409, "RELEASE_DIGEST_MISMATCH", "历史会话没有可核验的配置发布");
        if (!environment.equals(pinned.environment())) throw mismatch();
        var retained = retained(actor);
        var snapshot = snapshot(code, pinned.releaseId(), pinned.digest(), pinned.environment(), true, actor, retained);
        return validateAdmission(snapshot, published, actor, retained);
    }

    public RunService.ConfigReference requireAdmission(String code, JsonNode request, Actor actor,
            RetainedAuthorization retained, JsonNode published) {
        String releaseId = published.path("configReleaseId").textValue();
        String digest = published.path("releaseDigest").textValue();
        if (releaseId == null || digest == null) throw unavailable();
        if (request != null && (request.has("configReleaseId") && !releaseId.equals(request.path("configReleaseId").textValue())
                || request.has("releaseDigest") && !digest.equals(request.path("releaseDigest").textValue())
                || request.has("environment") && !environment.equals(request.path("environment").textValue())))
            throw mismatch();
        return validateAdmission(snapshot(code, releaseId, digest, environment, true, actor, retained),
                published, actor, retained);
    }

    RetainedAuthorization retained(Actor actor) {
        if (!clients.iamEnabled()) return null;
        var current = AuthorityContext.current();
        return AuthorityContext.requireInitialFor(actor, current.call().resource());
    }

    private RunService.ConfigReference validateAdmission(JsonNode snapshot, JsonNode published,
            Actor actor, RetainedAuthorization retained) {
        if (snapshot.path("appVersion").intValue() != published.path("versionNo").intValue()
                || !snapshot.path("candidateSha256").asText().equals(published.path("candidateSha256").asText()))
            throw mismatch();
        startup.requireReady();
        var blocked = failed(collect(snapshot, actor, retained));
        if (!blocked.isEmpty()) {
            LoggerFactory.getLogger(ResourceManifestService.class).warn(
                    "AUDIT RESOURCE_NOT_LOADABLE app={} release={} reasons={}",
                    snapshot.path("appCode").asText(), snapshot.path("configReleaseId").asText(),
                    blocked.stream().map(ResourceEntry::reasonCode).toList());
            throw new ResourceRejected(blocked);
        }
        return new RunService.ConfigReference(snapshot.path("configReleaseId").textValue(),
                snapshot.path("releaseDigest").textValue(), snapshot.path("environment").textValue(),
                snapshot.path("environmentBindingRevs").deepCopy(), fixedConnections(snapshot),
                snapshot.path("manifest").deepCopy());
    }

    private JsonNode snapshot(String code, String releaseId, String digest, String environment, boolean admission,
            Actor actor, RetainedAuthorization retained) {
        var value = clients.deployResourceSnapshot(code, releaseId, digest, environment, admission, actor, retained);
        if (value == null || !code.equals(value.path("appCode").textValue())
                || !value.path("configReleaseId").asText().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
                || !value.path("releaseDigest").asText().matches("[a-f0-9]{64}")
                || !value.path("appVersion").isIntegralNumber() || value.path("appVersion").asInt() < 1
                || !value.path("candidateSha256").asText().matches("[a-f0-9]{64}")
                || !value.path("environmentBindingRevs").isArray() || value.path("environmentBindingRevs").isEmpty()
                || !value.path("appResourceChecks").isArray() || !value.path("modelReferences").isArray())
            throw unavailable();
        if (releaseId != null && !releaseId.equals(value.path("configReleaseId").textValue())
                || digest != null && !digest.equals(value.path("releaseDigest").textValue())
                || environment != null && !environment.equals(value.path("environment").textValue()))
            throw mismatch();
        DeployResourceRoutes.requireEnvironment(actor, value.path("environment").textValue());
        for (var binding : value.path("environmentBindingRevs")) {
            if (!binding.isObject() || !value.path("environment").textValue().equals(binding.path("environment").textValue())
                    || !Set.of("integration-profile", "connection-profile").contains(binding.path("kind").asText()))
                throw unavailable();
        }
        var manifest = value.path("manifest");
        if (manifest.isNull() && value.path("manifestRevision").isNull() && value.path("manifestDigest").isNull())
            return value;
        if (!manifest.isObject() || !value.path("manifestRevision").isIntegralNumber()
                || value.path("manifestRevision").asInt() < 1
                || !Digest.sha256(Json.canonical(manifest)).equals(value.path("manifestDigest").textValue()))
            throw unavailable();
        return value;
    }

    private List<ResourceEntry> collect(JsonNode snapshot, Actor actor, RetainedAuthorization retained) {
        var entries = new ArrayList<ResourceEntry>();
        for (var check : snapshot.path("appResourceChecks")) entries.add(check(check));
        var manifest = snapshot.path("manifest");
        if (manifest.isNull()) {
            entries.add(entry("MANIFEST", snapshot.path("configReleaseId").asText(), "MISSING", "MANIFEST_NOT_PINNED"));
            return entries;
        }
        var modelRefs = new LinkedHashMap<String, JsonNode>();
        for (var model : snapshot.path("modelReferences"))
            modelRefs.put(modelRef(model), model);
        var model = manifest.path("model");
        modelRefs.putIfAbsent(modelRef(model.path("defaultBinding")), model.path("defaultBinding"));
        for (var binding : model.path("nodeBindings")) modelRefs.putIfAbsent(modelRef(binding), binding);
        var models = Json.mapper().createArrayNode();
        modelRefs.forEach((ref, binding) -> {
            if (!ref.equals("/") && binding.path("providerCode").isTextual() && binding.path("modelName").isTextual())
                models.addObject().put("kind", "MODEL").put("ref", ref).set("binding", binding);
            else entries.add(entry("MODEL", ref, "MISSING", "MODEL_BINDING_INVALID"));
        });
        var skills = Json.mapper().createArrayNode();
        for (var guide : manifest.path("skills").path("guideRefs"))
            skills.addObject().put("kind", "GUIDE").put("ref", guide.asText());
        var toolRefs = new java.util.LinkedHashSet<String>();
        for (var tool : manifest.path("skills").path("toolGrants")) toolRefs.add(toolRef(tool));
        for (var tool : snapshot.path("skillReferences")) toolRefs.add(toolRef(tool));
        for (String ref : toolRefs) skills.addObject().put("kind", "SKILL").put("ref", ref);
        for (var plugin : manifest.path("plugins")) {
            skills.addObject().put("kind", "PLUGIN")
                    .put("ref", plugin.path("pluginCode").asText() + "@" + plugin.path("version").asText())
                    .set("capabilities", plugin.path("capabilities"));
            for (var capability : plugin.path("capabilities"))
                if (capability.asText().startsWith("MCP_CONNECTION:"))
                    skills.addObject().put("kind", "MCP").put("ref", capability.asText().substring("MCP_CONNECTION:".length()));
        }
        entries.addAll(checkRemote("model", snapshot, models, actor, retained));
        entries.addAll(checkRemote("skill", snapshot, skills, actor, retained));
        var context = manifest.path("contextPolicy");
        int maxTurns = context.path("maxTurns").asInt();
        boolean valid = maxTurns > 0 && maxTurns <= 200 && context.path("contextBudget").asInt() > 0;
        entries.add(entry("CONTEXT_POLICY", "contextPolicy", valid ? "OK" : "MISSING",
                valid ? "CONTEXT_POLICY_PINNED" : "CONTEXT_POLICY_INVALID"));
        if (manifest.path("memoryPolicy").isObject())
            entries.add(entry("MEMORY_POLICY", "memoryPolicy", "OK", "MEMORY_POLICY_PINNED"));
        return List.copyOf(entries);
    }

    private List<ResourceEntry> checkRemote(String service, JsonNode snapshot, ArrayNode refs,
            Actor actor, RetainedAuthorization retained) {
        if (refs.isEmpty()) return List.of();
        try {
            var body = Json.tree(Map.of("appCode", snapshot.path("appCode"),
                    "environment", snapshot.path("environment"), "resources", refs,
                    "connectionRefs", fixedConnections(snapshot)));
            var result = clients.deployResourceChecks(service, body, actor, retained).path("resources");
            if (!result.isArray() || result.size() != refs.size()) throw unavailable();
            var checked = new ArrayList<ResourceEntry>();
            for (int i = 0; i < refs.size(); i++) {
                var resource = check(result.get(i));
                if (!resource.kind().equals(refs.get(i).path("kind").asText())
                        || !resource.ref().equals(refs.get(i).path("ref").asText())) throw unavailable();
                checked.add(resource);
            }
            return checked;
        } catch (PlatformException failure) {
            if (failure.status() == 401 || failure.status() == 403) throw failure;
        } catch (org.springframework.web.client.RestClientException failure) {
            // Connection failures are projected against the exact requested resource references.
        }
        var failed = new ArrayList<ResourceEntry>();
        for (var ref : refs) failed.add(entry(ref.path("kind").asText(), ref.path("ref").asText(),
                "CONNECTION_FAILED", service.equals("model") ? "MODEL_GATEWAY_UNAVAILABLE" : "SKILL_REGISTRY_UNAVAILABLE"));
        return failed;
    }

    private static ResourceEntry check(JsonNode row) {
        String kind = row.path("kind").asText();
        String ref = row.path("ref").asText();
        String status = row.path("status").asText();
        String reason = row.path("reasonCode").asText();
        if (kind.isBlank() || ref.isBlank() || !STATES.contains(status)
                || !reason.matches("[A-Z0-9_-]{1,80}") || !"ADMISSION".equals(row.path("stage").asText()))
            throw unavailable();
        return entry(kind, ref, status, reason);
    }

    private static ArrayNode fixedConnections(JsonNode snapshot) {
        var refs = Json.mapper().createArrayNode();
        for (var binding : snapshot.path("environmentBindingRevs"))
            if ("connection-profile".equals(binding.path("kind").asText())) {
                ObjectNode ref = binding.deepCopy();
                ref.remove("kind");
                refs.add(ref);
            }
        return refs;
    }

    private static String modelRef(JsonNode binding) {
        return binding.path("providerCode").asText() + "/" + binding.path("modelName").asText();
    }

    private static String toolRef(JsonNode binding) {
        return binding.path("skillCode").asText() + "@" + binding.path("version").asInt();
    }

    private static ResourceEntry entry(String kind, String ref, String status, String reason) {
        return new ResourceEntry(kind, ref, status, "ADMISSION", reason);
    }

    private static List<ResourceEntry> failed(List<ResourceEntry> resources) {
        return resources.stream().filter(entry -> !"OK".equals(entry.status())).toList();
    }

    private static PlatformException mismatch() {
        return new PlatformException(409, "RELEASE_DIGEST_MISMATCH", "配置发布与运行环境或候选不匹配");
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "RUN_CONFIG_UNAVAILABLE", "权威发布快照暂不可验证");
    }
}
