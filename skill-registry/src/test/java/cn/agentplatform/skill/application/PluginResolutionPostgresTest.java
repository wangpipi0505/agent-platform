package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.DelegationRef;
import cn.agentplatform.common.authority.EvaluationCandidateBinding;
import cn.agentplatform.common.authority.OperationBinding;
import cn.agentplatform.common.authority.PortalRuntimeRoutes;
import cn.agentplatform.common.authority.ResourceBinding;
import cn.agentplatform.common.authority.ServiceCall;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.common.authority.VerifiedAuthority;
import cn.agentplatform.skill.api.PluginResolveController;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

@EnabledIfEnvironmentVariable(named = "AGENT_DB_PASSWORD", matches = ".+")
class PluginResolutionPostgresTest {
    private static final String APP = "document-trial";
    private static final String OTHER_APP = "other-document-trial";
    private static final String CODE = "platform-docs-canary";
    private static final String VERSION = "1.0.0";
    private static final String PACKAGE_SHA = "a".repeat(64);
    private static final int SKILL_VERSION = 3;
    private static final String READ = "doc_docx_read";
    private static final String WRITE = "doc_docx_write";
    private static JdbcTemplate db;
    private static PluginResolution resolver;
    private static PluginGovernance governance;

    private Actor actor;
    private Skill read;
    private Skill write;

    @BeforeAll
    static void migratePluginSchema() {
        String database = "agent_plugin_26_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String password = System.getenv("AGENT_DB_PASSWORD");
        var localAdmin = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:25432/postgres", "agent_v12", password));
        localAdmin.execute("create database " + database);
        var dataSource = new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:25432/" + database, "agent_v12", password);
        Flyway.configure().dataSource(dataSource).schemas("skill").defaultSchema("skill")
                .locations("classpath:db/migration").load().migrate();
        db = new JdbcTemplate(dataSource);
        var tx = new DataSourceTransactionManager(dataSource);
        resolver = new PluginResolution(db, tx);
        governance = new PluginGovernance(db, tx);
    }

    @BeforeEach
    void seedPublishedExactSkills() {
        String tenant = "resolver-" + UUID.randomUUID().toString().substring(0, 12);
        actor = new Actor(tenant, "publisher", Set.of("ADMIN"), Map.of());
        var jwt = Jwt.withTokenValue("local-test-actor").header("alg", "HS256").subject(actor.principalId())
                .claim("tenant_id", actor.tenantId()).claim("roles", List.copyOf(actor.roles())).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        read = skill(READ);
        write = skill(WRITE);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void buildPinsFromTheFixedCatalogAndExecutionIgnoresLatestPointer() {
        var version = packageVersion(false);
        grant(version, "WORKSPACE", APP, read);
        var build = resolver.resolve(build(APP), buildRequest(APP, read));
        assertEquals(1, build.plugins().size());
        var exact = build.plugins().getFirst();
        assertEquals(version.versionId(), exact.pluginVersionId());
        assertEquals(version.manifestDigest(), exact.manifestDigest());
        assertEquals(CODE, exact.source().packageId());
        assertEquals(VERSION, exact.source().packageVersion());
        assertEquals(712, exact.source().packageVersionId());
        assertEquals(PACKAGE_SHA, exact.source().packageSha256());
        assertEquals(read.id(), exact.capabilities().getFirst().skillVersionId());
        assertEquals(read.digest(), exact.capabilities().getFirst().digest());

        long pointer = db.queryForObject("""
                insert into skill.plugin_version(tenant_id,plugin_id,source_id,version,manifest,manifest_digest,capabilities,status)
                select tenant_id,plugin_id,source_id,'2.0.0',manifest,manifest_digest,capabilities,'DISCOVERED'
                from skill.plugin_version where id=? returning id
                """, Long.class, version.versionId());
        db.update("update skill.plugin set latest_version_id=? where id=?", pointer, version.pluginId());
        assertEquals(build, resolver.resolve(engine(actor, APP), frozenRequest(APP, version, read)));
    }

    @Test
    void rejectsWrongWorkspaceTenantOrMissingFrozenProof() {
        var version = packageVersion(false);
        grant(version, "WORKSPACE", APP, read);
        denied(() -> resolver.resolve(engine(actor, OTHER_APP), frozenRequest(OTHER_APP, version, read)));
        var differentTenant = new Actor("other-tenant", actor.principalId(), actor.roles(), actor.attributes());
        denied(() -> resolver.resolve(engine(differentTenant, APP), frozenRequest(APP, version, read)));
        var wrongScope = assertThrows(PlatformException.class,
                () -> resolver.resolve(engine(actor, APP), frozenRequest(OTHER_APP, version, read)));
        assertEquals("AUTHORITY_RESOURCE_MISMATCH", wrongScope.code());
        denied(() -> resolver.resolve(engine(actor, APP), buildRequest(APP, read)));
        var wrongManifest = new PluginResolution.PluginPin(CODE, VERSION, version.versionId(), "b".repeat(64),
                List.of(capability(read, read.digest())));
        var wrongSkill = new PluginResolution.PluginPin(CODE, VERSION, version.versionId(), version.manifestDigest(),
                List.of(capability(read, "c".repeat(64))));
        denied(() -> resolver.resolve(engine(actor, APP), new PluginResolution.Request(APP, List.of(wrongManifest))));
        denied(() -> resolver.resolve(engine(actor, APP), new PluginResolution.Request(APP, List.of(wrongSkill))));
    }

    @Test
    void authorizesTheUnionOfOnlyMatchingActiveGrantSubsetsAndRechecksRevocation() throws IOException {
        var version = packageVersion(false);
        grant(version, "TENANT", actor.tenantId(), read);
        long otherGrant = grant(version, "WORKSPACE", OTHER_APP, write);
        denied(() -> resolver.resolve(build(APP), buildRequest(APP, read, write)));
        long localGrant = grant(version, "WORKSPACE", APP, write);
        assertEquals(2, resolver.resolve(build(APP), buildRequest(APP, read, write)).plugins().getFirst().capabilities().size());
        assertTrue(otherGrant > 0);

        var downstream = new AtomicInteger();
        var peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/dispatch", exchange -> {
            downstream.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        peer.start();
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            var localRequest = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + peer.getAddress().getPort() + "/dispatch"))
                    .timeout(Duration.ofSeconds(2)).POST(HttpRequest.BodyPublishers.noBody()).build();
            Runnable dispatch = () -> {
                resolver.resolve(engine(actor, APP), frozenRequest(APP, version, write));
                try {
                    assertEquals(204, http.send(localRequest, HttpResponse.BodyHandlers.discarding()).statusCode());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                } catch (IOException failure) {
                    throw new AssertionError(failure);
                }
            };
            dispatch.run();
            governance.revoke(Long.toString(localGrant), Map.of("reason", "remove this workspace capability"));
            denied(dispatch::run);
            assertEquals(1, downstream.get());
        } finally {
            peer.stop(0);
        }
        assertEquals(1, resolver.resolve(engine(actor, APP), frozenRequest(APP, version, read)).plugins().size());
        assertEquals(2, resolver.resolve(engine(actor, OTHER_APP), frozenRequest(OTHER_APP, version, read, write))
                .plugins().getFirst().capabilities().size());
    }

    @Test
    void stopsDisabledVersionsAndSourcesButAllowsExactAlreadyFrozenArchivedSkill() {
        var version = packageVersion(false);
        grant(version, "WORKSPACE", APP, read);
        db.update("update skill.skill_version set status='ARCHIVED' where id=?", read.id());
        denied(() -> resolver.resolve(build(APP), buildRequest(APP, read)));
        long currentSource = db.queryForObject("""
                insert into skill.plugin_source(tenant_id,code,name,source_type,location,created_by)
                values(?,'replacement-source','New source','CAPABILITY_PACKAGE',?,'admin') returning id
                """, Long.class, actor.tenantId(), CODE + "@1.1.0");
        db.update("update skill.plugin set source_id=? where id=?", currentSource, version.pluginId());
        assertEquals(read.id(), resolver.resolve(engine(actor, APP), frozenRequest(APP, version, read))
                .plugins().getFirst().capabilities().getFirst().skillVersionId());
        db.update("update skill.plugin_source set status='DISABLED' where id=?", version.sourceId());
        denied(() -> resolver.resolve(engine(actor, APP), frozenRequest(APP, version, read)));
        db.update("update skill.plugin_source set status='ACTIVE' where id=?", version.sourceId());
        db.update("update skill.plugin_version set status='DISABLED' where id=?", version.versionId());
        denied(() -> resolver.resolve(engine(actor, APP), frozenRequest(APP, version, read)));
        db.update("update skill.plugin_version set status='ENABLED' where id=?", version.versionId());
        db.update("update skill.plugin set status='DISABLED' where id=?", version.pluginId());
        denied(() -> resolver.resolve(engine(actor, APP), frozenRequest(APP, version, read)));
    }

    @Test
    void rejectsDemoRecordsAndUnversionedCapabilitiesThroughTheNewExecutionResolver() {
        var demo = packageVersion(true, false);
        grant(demo, "WORKSPACE", APP, read);
        denied(() -> resolver.resolve(engine(actor, APP), frozenRequest(APP, demo, read)));
        var bare = new PluginResolution.PluginPin(CODE, VERSION, null, null,
                List.of(new PluginResolution.Capability("SKILL", READ, null)));
        assertThrows(PlatformException.class,
                () -> resolver.resolve(build(APP), new PluginResolution.Request(APP, List.of(bare))));
    }

    @Test
    void rejectsDemoSourceEvenWhenNoManifestFlagIsPresent() {
        var demo = packageVersion(false, true);
        grant(demo, "WORKSPACE", APP, read);
        denied(() -> resolver.resolve(engine(actor, APP), frozenRequest(APP, demo, read)));
    }

    @Test
    void matchingManifestAndGrantCannotAuthorizeAnInconsistentPackageSkillPin() {
        var mismatchedPin = packageVersion(false, false, write.id());
        grant(mismatchedPin, "WORKSPACE", APP, read);
        denied(() -> resolver.resolve(build(APP), buildRequest(APP, read)));
        denied(() -> resolver.resolve(engine(actor, APP), frozenRequest(APP, mismatchedPin, read)));
    }

    @Test
    void matchesTheExactSignedDiagnosticAppAndRejectsGenericRuntimeResources() {
        var version = packageVersion(false);
        grant(version, "WORKSPACE", APP, read);
        var diagnostic = PortalRuntimeRoutes.call(new ServiceRoutePolicy(), "GET", PortalRuntimeRoutes.RESOURCE_MANIFEST,
                new String[] {APP}).resource();
        assertEquals(1, resolver.resolve(authority(actor, "engine", diagnostic), frozenRequest(APP, version, read)).plugins().size());
        var other = PortalRuntimeRoutes.call(new ServiceRoutePolicy(), "GET", PortalRuntimeRoutes.RESOURCE_MANIFEST,
                new String[] {OTHER_APP}).resource();
        assertEquals("AUTHORITY_RESOURCE_MISMATCH", assertThrows(PlatformException.class,
                () -> resolver.resolve(authority(actor, "engine", other), frozenRequest(APP, version, read))).code());
        assertEquals("AUTHORITY_RESOURCE_MISMATCH", assertThrows(PlatformException.class, () -> resolver.resolve(
                authority(actor, "engine", PortalRuntimeRoutes.appResource(APP)), frozenRequest(APP, version, read))).code());
    }

    @Test
    void controllerRequiresVerifiedAuthorityAndRejectsAnIdentityOverrideInTheBody() {
        var version = packageVersion(false);
        grant(version, "WORKSPACE", APP, read);
        var controller = new PluginResolveController(resolver);
        var request = (ObjectNode) Json.tree(buildRequest(APP, read));
        assertEquals("AUTHORITY_CONTEXT_MISSING", assertThrows(PlatformException.class,
                () -> controller.resolve(request)).code());
        try (var scope = AuthorityContext.bind(build(APP))) {
            var allowed = Json.tree(controller.resolve(request));
            assertEquals(CODE, allowed.path("data").path("plugins").path(0).path("pluginCode").textValue());
            request.put("tenantId", "another-tenant");
            var invalid = assertThrows(PlatformException.class, () -> controller.resolve(request));
            assertEquals("INVALID_JSON", invalid.code());
        }
    }

    private static void denied(Runnable operation) {
        var rejection = assertThrows(PlatformException.class, operation::run);
        assertEquals(403, rejection.status());
        assertEquals("PLUGIN_TOOL_NOT_AUTHORIZED", rejection.code());
    }

    private Skill skill(String code) {
        String contract = Json.write(Map.of("type", "HTTP", "invocationKind", "SYNC", "endpoint", "http://127.0.0.1:9/" + code));
        String digest = Digest.sha256(Json.canonical(Json.read(contract)));
        db.update("insert into skill.skill(tenant_id,code,name,kind,status) values(?,?,?,'TOOL','PUBLISHED')",
                actor.tenantId(), code, code);
        long id = db.queryForObject("""
                insert into skill.skill_version(tenant_id,skill_code,version_no,status,contract,sha256,semantic_digest,published_at)
                values(?,?,?,'PUBLISHED',?::jsonb,?,?,statement_timestamp()) returning id
                """, Long.class, actor.tenantId(), code, SKILL_VERSION, contract, digest, digest);
        return new Skill(code, id, digest);
    }

    private Version packageVersion(boolean demo) {
        return packageVersion(demo, demo);
    }

    private Version packageVersion(boolean demoManifest, boolean demoSource) {
        return packageVersion(demoManifest, demoSource, read.id());
    }

    private Version packageVersion(boolean demoManifest, boolean demoSource, long readVersionId) {
        long source = db.queryForObject("""
                insert into skill.plugin_source(tenant_id,code,name,source_type,location,status,created_by)
                values(?,'fixed-source','fixed source','CAPABILITY_PACKAGE',?,'ACTIVE','tester') returning id
                """, Long.class, actor.tenantId(), demoSource ? "demo://capability-pack/route1" : CODE + "@" + VERSION);
        long plugin = db.queryForObject("""
                insert into skill.plugin(tenant_id,code,name,source_id,status,created_by)
                values(?,?,?,?,'ACTIVE','tester') returning id
                """, Long.class, actor.tenantId(), CODE, CODE, source);
        var manifest = Json.object().put("pluginCode", CODE).put("version", VERSION).put("sourceType", "CAPABILITY_PACKAGE")
                .put("packageVersionId", 712).put("packageSha256", PACKAGE_SHA);
        manifest.set("skills", Json.tree(List.of(
                Map.of("code", read.code(), "version", SKILL_VERSION, "versionId", readVersionId, "sha256", read.digest()),
                Map.of("code", write.code(), "version", SKILL_VERSION, "versionId", write.id(), "sha256", write.digest()))));
        if (demoManifest) manifest.put("demo", true);
        String digest = Digest.sha256(Json.canonical(manifest));
        long id = db.queryForObject("""
                insert into skill.plugin_version(tenant_id,plugin_id,source_id,version,manifest,manifest_digest,capabilities,status)
                values(?,?,?,?,?::jsonb,?,?::jsonb,'ENABLED') returning id
                """, Long.class, actor.tenantId(), plugin, source, VERSION, Json.write(manifest), digest,
                Json.write(List.of(capabilityMap(read), capabilityMap(write))));
        db.update("update skill.plugin set latest_version_id=? where id=?", id, plugin);
        return new Version(id, plugin, source, digest);
    }

    private long grant(Version version, String type, String grantee, Skill skill) {
        var grant = governance.grant(version.versionId(), Map.of(
                "granteeType", type, "granteeCode", grantee, "capabilities", List.of(capabilityMap(skill))));
        return ((Number) grant.get("grantId")).longValue();
    }

    private VerifiedAuthority build(String appCode) {
        return authority(actor, "app", EvaluationCandidateBinding.publication(appCode));
    }

    private static VerifiedAuthority engine(Actor actor, String appCode) {
        return authority(actor, "engine", new ResourceBinding("app-version", appCode + "@4", "d".repeat(64)));
    }

    private static VerifiedAuthority authority(Actor actor, String caller, ResourceBinding root) {
        var now = Instant.now();
        var subject = new SubjectKey(actor.tenantId(), actor.principalId());
        var call = new ServiceCall("skill", "plugins.resolve", root);
        var delegation = new DelegationRef("test-grant", subject, now.plusSeconds(120));
        var operation = new OperationBinding("test-operation", "PORTAL", "PORTAL", now.minusSeconds(1),
                now.plusSeconds(120), delegation.value(), subject, root, "e".repeat(64));
        return new VerifiedAuthority(actor, caller, call, delegation, "test-authorization", now, now.plusSeconds(60),
                "test-decision", operation);
    }

    private static PluginResolution.Request buildRequest(String app, Skill... skills) {
        return new PluginResolution.Request(app, List.of(new PluginResolution.PluginPin(CODE, VERSION, null, null,
                java.util.Arrays.stream(skills).map(skill -> capability(skill, null)).toList())));
    }

    private static PluginResolution.Request frozenRequest(String app, Version version, Skill... skills) {
        return new PluginResolution.Request(app, List.of(new PluginResolution.PluginPin(CODE, VERSION, version.versionId(),
                version.manifestDigest(), java.util.Arrays.stream(skills).map(skill -> capability(skill, skill.digest())).toList())));
    }

    private static PluginResolution.Capability capability(Skill skill, String digest) {
        return new PluginResolution.Capability("SKILL", skill.code() + "@" + SKILL_VERSION, digest);
    }

    private static Map<String, Object> capabilityMap(Skill skill) {
        var exact = capability(skill, skill.digest());
        return Map.of("type", exact.type(), "ref", exact.ref(), "digest", exact.digest());
    }

    private record Skill(String code, long id, String digest) {}
    private record Version(long versionId, long pluginId, long sourceId, String manifestDigest) {}
}
