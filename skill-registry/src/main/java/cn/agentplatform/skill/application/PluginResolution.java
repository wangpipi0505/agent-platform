package cn.agentplatform.skill.application;

import cn.agentplatform.common.CapabilityPluginSource;
import cn.agentplatform.common.CapabilityPluginSource.SkillPin;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.CapabilityPackageSourceCalls;
import cn.agentplatform.common.authority.EvaluationCandidateBinding;
import cn.agentplatform.common.authority.IntegrationTaskRoutes;
import cn.agentplatform.common.authority.PortalRuntimeRoutes;
import cn.agentplatform.common.authority.ResourceBinding;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.common.authority.VerifiedAuthority;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** One authorization decision for build prechecks and fresh dispatch. Previously accepted receipts never use it. */
@Service
public final class PluginResolution {
    public static final String ACTION = "plugins.resolve";
    private static final String PACKAGE = "CAPABILITY_PACKAGE";
    private static final String SKILL = "SKILL";
    private static final int MAX_ENTRIES = 256;
    private static final String CODE = "[A-Za-z][A-Za-z0-9_-]{0,63}";
    private static final Pattern APP_CODE = Pattern.compile(CODE);
    private static final Pattern APP_REVISION = Pattern.compile("(" + CODE + ")@([1-9][0-9]{0,18})");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SKILL_REF = Pattern.compile(CODE + "@[1-9][0-9]{0,9}");
    private static final ServiceRoutePolicy ROUTES = new ServiceRoutePolicy();

    public record Request(String appCode, List<PluginPin> plugins) {}
    public record PluginPin(String pluginCode, String version, Long pluginVersionId, String manifestDigest,
                            List<Capability> capabilities) {}
    public record Capability(String type, String ref, String digest) {}

    public record Result(String appCode, List<ResolvedPlugin> plugins) {
        public Result {
            plugins = List.copyOf(plugins);
        }
    }

    public record ResolvedPlugin(String pluginCode, String version, long pluginVersionId, String manifestDigest,
                                 ResolvedSource source, List<ResolvedSkill> capabilities) {
        public ResolvedPlugin {
            capabilities = List.copyOf(capabilities);
        }
    }

    public record ResolvedSource(String type, String packageId, String packageVersion, long packageVersionId,
                                 String packageSha256) {}
    public record ResolvedSkill(String type, String ref, String digest, String skillCode, int skillVersion,
                                long skillVersionId) {}

    private record Scope(String tenant, String workspace, boolean frozenExecution) {}
    private record CatalogVersion(long id, String manifestDigest, String manifest, String capabilities, String location) {}
    private record PublishedSkill(String status, String digest, String contract) {}
    private record PackageBinding(ResolvedSource source, Map<Capability, SkillPin> members) {}

    private final JdbcTemplate db;
    private final TransactionTemplate read;

    public PluginResolution(JdbcTemplate db, PlatformTransactionManager transactions) {
        this.db = db;
        this.read = new TransactionTemplate(transactions);
        this.read.setReadOnly(true);
        this.read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Result resolve(VerifiedAuthority authority, Request request) {
        if (request == null || !matches(APP_CODE, request.appCode())
                || request.plugins() == null || request.plugins().isEmpty() || request.plugins().size() > MAX_ENTRIES)
            throw invalid();
        var scope = scope(authority, request.appCode());
        validatePins(request.plugins(), scope.frozenExecution());
        // Each decision uses a new MVCC snapshot for all requested capabilities. We do not cache a
        // successful decision or reuse it on another dispatch after a grant or source changes.
        return read.execute(status -> new Result(scope.workspace(), request.plugins().stream()
                .map(plugin -> resolve(scope, plugin)).toList()));
    }

    private ResolvedPlugin resolve(Scope scope, PluginPin requested) {
        var pinned = findVersion(scope.tenant(), requested.pluginCode(), requested.version());
        if ((requested.pluginVersionId() != null && requested.pluginVersionId() != pinned.id())
                || (requested.manifestDigest() != null && !requested.manifestDigest().equals(pinned.manifestDigest())))
            throw unauthorized();
        var binding = packageBinding(pinned, requested);
        var grants = liveCapabilities(scope, pinned.id());
        var resolved = new ArrayList<ResolvedSkill>(requested.capabilities().size());
        for (var request : requested.capabilities()) {
            var selected = new Capability(request.type(), request.ref(),
                    request.digest() == null ? digestOf(binding, request.ref()) : request.digest());
            var skill = binding.members().get(selected);
            if (skill == null || !grants.contains(selected)) throw unauthorized();
            verifyPublishedSkill(scope, skill);
            resolved.add(new ResolvedSkill(SKILL, selected.ref(), selected.digest(),
                    skill.code(), skill.version(), skill.versionId()));
        }
        return new ResolvedPlugin(requested.pluginCode(), requested.version(), pinned.id(),
                pinned.manifestDigest(), binding.source(), resolved);
    }

    private CatalogVersion findVersion(String tenant, String code, String version) {
        return db.query("""
                select v.id, v.manifest_digest, v.manifest::text, v.capabilities::text, s.location
                from skill.plugin p
                join skill.plugin_version v on v.plugin_id=p.id and v.tenant_id=p.tenant_id
                join skill.plugin_source s on s.id=v.source_id and s.id=p.source_id and s.tenant_id=p.tenant_id
                where p.tenant_id=? and p.code=? and v.version=?
                    and p.status='ACTIVE' and v.status='ENABLED' and s.status='ACTIVE'
                    and s.source_type='CAPABILITY_PACKAGE'
                """, (row, ignored) -> new CatalogVersion(row.getLong(1), row.getString(2), row.getString(3),
                row.getString(4), row.getString(5)), tenant, code, version).stream().findFirst()
                .orElseThrow(PluginResolution::unauthorized);
    }

    private static PackageBinding packageBinding(CatalogVersion pinned, PluginPin requested) {
        var manifest = Json.read(pinned.manifest());
        var demo = manifest.path("demo");
        if (!manifest.isObject() || (!demo.isMissingNode() && (!demo.isBoolean() || demo.booleanValue()))
                || !Digest.sha256(Json.canonical(manifest)).equals(pinned.manifestDigest())
                || !PACKAGE.equals(manifest.path("sourceType").textValue())
                || !requested.pluginCode().equals(manifest.path("pluginCode").textValue())
                || !requested.version().equals(manifest.path("version").textValue())
                || pinned.location().startsWith("demo://") || pinned.location().startsWith("fixture://"))
            throw unauthorized();
        var receipt = fixedPackage(pinned.location(), manifest, requested);
        var members = new LinkedHashMap<Capability, SkillPin>();
        for (var skill : receipt.skills()) {
            members.put(new Capability(SKILL, skill.code() + "@" + skill.version(), skill.sha256()), skill);
        }
        if (!members.keySet().equals(storedCapabilities(Json.read(pinned.capabilities())))) throw unauthorized();
        var source = new ResolvedSource(PACKAGE, receipt.packageId(), receipt.version(),
                receipt.packageVersionId(), receipt.sha256());
        return new PackageBinding(source, Map.copyOf(members));
    }

    private static CapabilityPluginSource fixedPackage(String location, JsonNode manifest, PluginPin requested) {
        var versionId = manifest.path("packageVersionId");
        var skills = manifest.path("skills");
        if (!versionId.isIntegralNumber() || !versionId.canConvertToLong() || !skills.isArray()
                || skills.size() > MAX_ENTRIES) throw unauthorized();
        try {
            var selector = CapabilityPackageSourceCalls.selector(location);
            if (!selector.id().equals(requested.pluginCode()) || !selector.version().equals(requested.version()))
                throw unauthorized();
            var pins = new ArrayList<SkillPin>(skills.size());
            for (var item : skills) {
                var version = item.path("version");
                var id = item.path("versionId");
                if (!item.isObject() || !version.isIntegralNumber() || !version.canConvertToInt()
                        || !id.isIntegralNumber() || !id.canConvertToLong()) throw unauthorized();
                pins.add(new SkillPin(item.path("code").textValue(), version.intValue(), id.longValue(),
                        item.path("sha256").textValue()));
            }
            var receipt = new CapabilityPluginSource(versionId.longValue(), selector.id(), selector.version(),
                    manifest.path("packageSha256").textValue(), pins);
            if (receipt.skills().size() != pins.size()) throw unauthorized();
            return receipt;
        } catch (PlatformException inconsistent) {
            throw unauthorized();
        }
    }

    private Set<Capability> liveCapabilities(Scope scope, long versionId) {
        var rows = db.query("""
                select capabilities::text from skill.plugin_grant
                where plugin_version_id=? and status='GRANTED'
                    and ((grantee_type='TENANT' and grantee_code=?)
                      or (grantee_type='WORKSPACE' and grantee_code=?))
                """, (row, ignored) -> row.getString(1), versionId, scope.tenant(), scope.workspace());
        var granted = new HashSet<Capability>();
        for (var row : rows) granted.addAll(storedCapabilities(Json.read(row)));
        return granted;
    }

    private static Set<Capability> storedCapabilities(JsonNode capabilities) {
        if (!capabilities.isArray() || capabilities.size() > MAX_ENTRIES) throw unauthorized();
        var distinct = new HashSet<Capability>();
        for (var item : capabilities) {
            String type = item.path("type").textValue(), reference = item.path("ref").textValue();
            String digest = item.path("digest").textValue();
            if (!item.isObject() || item.size() != 3 || !SKILL.equals(type) || !matches(SKILL_REF, reference)
                    || !matches(SHA, digest) || !distinct.add(new Capability(type, reference, digest)))
                throw unauthorized();
        }
        return distinct;
    }

    private static String digestOf(PackageBinding binding, String reference) {
        return binding.members().keySet().stream().filter(item -> item.ref().equals(reference))
                .findFirst().orElseThrow(PluginResolution::unauthorized).digest();
    }

    private void verifyPublishedSkill(Scope scope, SkillPin pin) {
        var stored = db.query("""
                select v.status,v.sha256,v.contract::text
                from skill.skill_version v
                join skill.skill s on s.tenant_id=v.tenant_id and s.code=v.skill_code
                where v.tenant_id=? and v.id=? and v.skill_code=? and v.version_no=?
                    and s.kind='TOOL' and s.status='PUBLISHED'
                """, (row, ignored) -> new PublishedSkill(row.getString(1), row.getString(2), row.getString(3)),
                scope.tenant(), pin.versionId(), pin.code(), pin.version()).stream().findFirst()
                .orElseThrow(PluginResolution::unauthorized);
        boolean usable = "PUBLISHED".equals(stored.status())
                || (scope.frozenExecution() && "ARCHIVED".equals(stored.status()));
        if (!usable || !pin.sha256().equals(stored.digest())
                || !pin.sha256().equals(Digest.sha256(Json.canonical(Json.read(stored.contract()))))) throw unauthorized();
    }

    private static void validatePins(List<PluginPin> requested, boolean frozen) {
        var plugs = new HashSet<String>();
        for (var plugin : requested) {
            if (plugin == null || !matches(APP_CODE, plugin.pluginCode())
                    || plugin.version() == null || plugin.version().isBlank() || plugin.version().length() > 64
                    || (plugin.pluginVersionId() != null && plugin.pluginVersionId() < 1)
                    || (plugin.manifestDigest() != null && !matches(SHA, plugin.manifestDigest()))
                    || plugin.capabilities() == null || plugin.capabilities().isEmpty()
                    || plugin.capabilities().size() > MAX_ENTRIES || !plugs.add(plugin.pluginCode() + "@" + plugin.version()))
                throw invalid();
            if (frozen && (plugin.pluginVersionId() == null || plugin.manifestDigest() == null)) throw unauthorized();
            var refs = new HashSet<String>();
            for (var capability : plugin.capabilities()) {
                if (capability == null || !SKILL.equals(capability.type()) || !matches(SKILL_REF, capability.ref())
                        || (capability.digest() != null && !matches(SHA, capability.digest()))
                        || !refs.add(capability.ref())) throw invalid();
                if (frozen && capability.digest() == null) throw unauthorized();
            }
        }
    }

    private static Scope scope(VerifiedAuthority authority, String appCode) {
        if (authority == null || authority.actor() == null || authority.operation() == null || authority.call() == null
                || authority.call().resource() == null || authority.expiresAt() == null
                || !authority.expiresAt().isAfter(Instant.now()) || !"skill".equals(authority.call().target())
                || !ACTION.equals(authority.call().action())) throw authorityMismatch();
        var actor = authority.actor();
        var operation = authority.operation();
        var root = authority.call().resource();
        if (!root.equals(operation.resource()) || !new SubjectKey(actor.tenantId(), actor.principalId()).equals(operation.subject())
                || operation.expiresAt() == null || !operation.expiresAt().isAfter(Instant.now())) throw authorityMismatch();
        boolean portal = "PORTAL".equals(operation.originKind());
        if ("app".equals(authority.caller()) && portal && buildRoot(root, appCode)) {
            return new Scope(actor.tenantId(), appCode, false);
        }
        if ("engine".equals(authority.caller()) && (portal || "INTEGRATION".equals(operation.originKind()))
                && (versionRoot(root, appCode) || (portal && diagnosticsRoot(root, appCode)))) {
            return new Scope(actor.tenantId(), appCode, true);
        }
        throw authorityMismatch();
    }

    private static boolean buildRoot(ResourceBinding root, String appCode) {
        if (EvaluationCandidateBinding.publication(appCode).equals(root)) return true;
        var identity = APP_REVISION.matcher(root.id());
        if (!EvaluationCandidateBinding.KIND.equals(root.kind()) || !identity.matches()
                || !appCode.equals(identity.group(1)) || !matches(SHA, root.versionDigest())) return false;
        try {
            return EvaluationCandidateBinding.of(appCode, Long.parseLong(identity.group(2)), root.versionDigest()).equals(root);
        } catch (NumberFormatException outOfRange) {
            return false;
        }
    }

    private static boolean versionRoot(ResourceBinding root, String appCode) {
        var identity = APP_REVISION.matcher(root.id());
        if (!IntegrationTaskRoutes.versionRoot(root) || !identity.matches() || !appCode.equals(identity.group(1))) return false;
        try {
            return Integer.parseInt(identity.group(2)) > 0;
        } catch (NumberFormatException outOfRange) {
            return false;
        }
    }

    private static boolean diagnosticsRoot(ResourceBinding root, String appCode) {
        return PortalRuntimeRoutes.call(ROUTES, "GET", PortalRuntimeRoutes.RESOURCE_MANIFEST, new String[] {appCode})
                .resource().equals(root);
    }

    private static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    private static PlatformException invalid() {
        return new PlatformException(400, "INVALID_PLUGIN_RESOLVE", "插件解析需要精确版本及有效能力引用");
    }

    private static PlatformException unauthorized() {
        return new PlatformException(403, "PLUGIN_TOOL_NOT_AUTHORIZED", "冻结插件能力不可用或当前工作区无权调用");
    }

    private static PlatformException authorityMismatch() {
        return new PlatformException(403, "AUTHORITY_RESOURCE_MISMATCH", "插件解析授权与当前应用不一致");
    }
}
