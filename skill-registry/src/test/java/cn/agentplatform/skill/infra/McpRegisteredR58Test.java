package cn.agentplatform.skill.infra;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.Actor;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import cn.agentplatform.common.authority.ServiceRoutePolicy;
import cn.agentplatform.common.authority.SubjectKey;
import cn.agentplatform.common.authority.VerifiedAuthority;
import cn.agentplatform.skill.api.McpConnectionController;
import cn.agentplatform.skill.application.ApprovedConnectionResolver;
import cn.agentplatform.skill.application.McpConnectionRegistry;
import cn.agentplatform.skill.application.SkillCatalog;
import cn.agentplatform.skill.application.SkillExecution;
import cn.agentplatform.skill.application.SkillGovernance;
import cn.agentplatform.skill.application.PluginCapabilityResolver;
import com.fasterxml.jackson.databind.JsonNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Real MCP peers and PG. Engine claim/result and model selection are controlled fixtures. */
@EnabledIfEnvironmentVariable(named = "AGENT_R58_TEST_JDBC",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:25459/agent_platform_r58_test")
class McpRegisteredR58Test {
    private static final AtomicLong CALLS = new AtomicLong(System.currentTimeMillis() * 10L);
    private static JdbcTemplate db;
    private static DataSourceTransactionManager tx;

    @BeforeAll
    static void database() {
        var source = new DriverManagerDataSource(System.getenv("AGENT_R58_TEST_JDBC"), "agent_v12", "");
        Flyway.configure().dataSource(source).schemas("skill").defaultSchema("skill")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        db = new JdbcTemplate(source);
        tx = new DataSourceTransactionManager(source);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void runningReplayAndLateBatchesPreserveLatestCompleteDirectory() throws Exception {
        try (var peer = new McpStreamableHttpTest.Peer("2025-06-18", false);
                var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            String tenant = "r58-race-" + UUID.randomUUID();
            identity(tenant);
            var catalog = new SkillCatalog(db, tx, mock(SkillClients.class), "http://fixture-app");
            var registry = new McpConnectionRegistry(db, tx, new WireMcpTransport(), catalog, null);
            registry.register(Map.of("code", "race", "name", "R58 race", "transport", "STREAMABLE_HTTP",
                    "baseEndpoint", peer.url(), "timeoutMs", 3500));
            for (String reason : List.of("MCP_DISCOVERY_BATCH_STALE", "MCP_CONNECTION_REVISION_STALE", "MCP_CONNECTION_DISABLED")) {
                var unblock = new CountDownLatch(1);
                peer.initializeBlocked = new CountDownLatch(1);
                peer.blockNextInitialize = unblock;
                var slower = requests.submit(() -> {
                    identity(tenant);
                    try {
                        return registry.discover("race", reason);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                });
                try {
                    assertTrue(peer.initializeBlocked.await(1, TimeUnit.SECONDS));
                    var running = registry.discover("race", reason);
                    assertEquals("RUNNING", running.get("status"));
                    switch (reason) {
                        case "MCP_DISCOVERY_BATCH_STALE" -> assertEquals("SUCCEEDED", registry.discover("race", "newer").get("status"));
                        case "MCP_CONNECTION_REVISION_STALE" -> registry.updateConfig("race", Map.of("requestId", "edit",
                                "expectedRevision", 1, "timeoutMs", 3600));
                        case "MCP_CONNECTION_DISABLED" -> registry.updateConfig("race", Map.of("requestId", "disable",
                                "expectedRevision", 2, "status", "DISABLED"));
                        default -> throw new AssertionError(reason);
                    }
                } finally {
                    unblock.countDown();
                }
                assertEquals(reason, ((PlatformException) assertThrows(ExecutionException.class,
                        () -> slower.get(3, TimeUnit.SECONDS)).getCause()).code());
                var failed = registry.discover("race", reason);
                assertEquals("FAILED", failed.get("status"));
                assertEquals(reason, failed.get("category"));
                assertEquals(2L, registry.connection("race").get("batchNo"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SSE_LEGACY", "STREAMABLE_HTTP", "PROFILE"})
    void realDiscoveryReviewEvidencePublicationAndCallForBothTransports(String path) throws Exception {
        boolean streamable = !"SSE_LEGACY".equals(path);
        boolean profile = "PROFILE".equals(path);
        try (var legacy = new McpAdapterTest.Peer(); var modern = new McpStreamableHttpTest.Peer("2025-03-26", true)) {
            String tenant = "r58-" + UUID.randomUUID();
            identity(tenant);
            String toolName = streamable ? "echo" : "lookup";
            Map<String, Object> args = streamable ? Map.of("value", 7) : Map.of("region", "A");
            var clients = mock(SkillClients.class);
            var catalog = new SkillCatalog(db, tx, clients, "http://fixture-app");
            var adapters = new SkillAdapters(mock(ArtifactStore.class), mock(AlgorithmAdapter.class));
            var approved = new ApprovedConnectionResolver(clients, new ConnectionResolutionReceipts(db), "http://fixture-app");
            var registry = new McpConnectionRegistry(db, tx, new WireMcpTransport(), catalog, approved);
            var execution = new SkillExecution(db, tx, catalog, adapters, clients, "http://fixture-engine");
            ReflectionTestUtils.invokeMethod(execution, "setMcpConnections", registry);
            var governance = new SkillGovernance(db, catalog, adapters, clients, "http://fixture-model", "http://fixture-engine");

            String profileRoute = "http://fixture-app/internal/connection-profiles/mcp-local/versions/3/resolve";
            if (profile) when(clients.get(profileRoute)).thenReturn(approvedProfile(modern.url(), true));
            registry.register(Map.of("code", "test", "name", "R58 wire", "transport", streamable ? "STREAMABLE_HTTP" : "SSE_LEGACY",
                    profile ? "endpointProfileRef" : "baseEndpoint", profile ? "mcp-local@3" : streamable ? modern.url() : legacy.url(),
                    "timeoutMs", 3000));
            registry.updateConfig("test", Map.of("requestId", "activate", "expectedRevision", 1, "status", "ACTIVE"));
            assertEquals(true, registry.test("test").get("ok"));
            var first = registry.discover("test", "first");
            assertEquals("SUCCEEDED", first.get("status"));
            assertEquals(first, registry.discover("test", "first"));
            var tool = tool(registry, toolName);
            var review = review(first, tool);
            String reference = registry.review("test", review).get("skillDraftRef").toString();
            assertEquals("mcp__test__" + toolName + "@1", reference);
            assertEquals(reference, registry.review("test", review).get("skillDraftRef"));
            assertEquals(streamable, tool.get("outputSchema") != null);

            String skill = reference.split("@", 2)[0];
            var draft = catalog.version(skill, 1);
            var body = new LinkedHashMap<>(SkillCatalog.object(draft.get("definition")));
            body.put("guard", Map.of("roles", List.of("ADMIN"), "attributes", Map.of("region", List.of())));
            draft = catalog.save(skill, body);
            long debug = CALLS.incrementAndGet();
            assertEquals("SUCCEEDED", execute(execution, clients, draft, args, debug, true).get("status"));
            assertEquals(true, governance.connection(skill, 1, Map.of("controlledCallId", debug)).get("ok"));
            when(clients.post(eq("http://fixture-model/internal/model/chat"), anyMap()))
                    .thenReturn(Json.tree(Map.of("toolCalls", List.of(Map.of("name", skill, "arguments", args)))));
            assertEquals(true, governance.acceptance(skill, 1, Map.of("modelEntryId", 1,
                    "cases", List.of(Map.of("question", "读回测试值", "expectSelected", skill, "expectArgs", args)))).get("pass"));
            var published = catalog.publish(skill, 1);
            if (profile) verifyWorkspaceProjection(registry, tenant, skill, published.get("sha256").toString());
            long formal = CALLS.incrementAndGet();
            assertEquals("SUCCEEDED", execute(execution, clients, published, args, formal, false).get("status"));
            var result = fact(tenant, formal);
            assertEquals(formal, result.path("mcpBinding").path("callId").asLong());
            assertEquals(tool.get("schemaDigest"), result.path("mcpBinding").path("schemaDigest").asText());
            assertEquals(2, streamable ? modern.methods.stream().filter("tools/call"::equals).count() : legacy.calls.get());

            if (profile) {
                when(clients.get(profileRoute)).thenReturn(approvedProfile(modern.url(), false));
                int before = modern.methods.size();
                assertEquals("CONNECTION_USE_NOT_GRANTED", assertThrows(PlatformException.class,
                        () -> registry.requireExecutable(published)).code());
                assertEquals(before, modern.methods.size(), "revocation must block initialize and tools/call");
                when(clients.get(profileRoute)).thenReturn(approvedProfile(modern.url(), true));
            }

            if (streamable) modern.outputSchema = Map.of("type", "object");
            else legacy.inputSchema = Map.of("type", "object");
            long changed = CALLS.incrementAndGet();
            assertEquals("FAILED", execute(execution, clients, published, args, changed, false).get("status"));
            assertEquals("MCP_TOOL_SCHEMA_CHANGED", fact(tenant, changed).path("error").path("code").asText());
            assertEquals(2, streamable ? modern.methods.stream().filter("tools/call"::equals).count() : legacy.calls.get());

            var next = registry.discover("test", "next");
            assertEquals(List.of(toolName), next.get("changed"));
            assertEquals("MCP_DISCOVERY_BATCH_STALE",
                    assertThrows(PlatformException.class, () -> registry.review("test", review)).code());
            assertEquals(skill + "@2", registry.review("test", review(next, tool(registry, toolName))).get("skillDraftRef"));
            assertEquals(published.get("mcpBinding"), catalog.version(skill, 1).get("mcpBinding"));

            registry.updateConfig("test", Map.of("requestId", "disable", "expectedRevision", 2, "status", "DISABLED"));
            int methodCount = streamable ? modern.methods.size() : legacy.methods.size();
            assertEquals("MCP_CONNECTION_DISABLED", assertThrows(PlatformException.class,
                    () -> registry.requireExecutable(published)).code());
            assertEquals(methodCount, streamable ? modern.methods.size() : legacy.methods.size());
        }
    }

    private static void verifyWorkspaceProjection(McpConnectionRegistry registry, String tenant, String skill, String skillDigest) {
        String connection = Json.write(Map.of("type", "MCP_CONNECTION", "ref", "test@2",
                "digest", PluginCapabilityResolver.connectionDigest("test", 2, "STREAMABLE_HTTP")));
        String grantedTool = Json.write(Map.of("type", "SKILL", "ref", skill + "@1", "digest", skillDigest));
        String all = "[" + connection + "," + grantedTool + "]";
        long source = db.queryForObject("insert into skill.plugin_source(tenant_id,code,name,source_type,location,created_by)"
                + " values(?,'local','Local','DIRECTORY','test','operator') returning id", Long.class, tenant);
        long plugin = db.queryForObject("insert into skill.plugin(tenant_id,code,name,source_id,created_by)"
                + " values(?,'local','Local',?,'operator') returning id", Long.class, tenant, source);
        long version = db.queryForObject("insert into skill.plugin_version(tenant_id,plugin_id,source_id,version,"
                + "manifest,manifest_digest,capabilities,status) values(?,?,?,'1','{}',?,?::jsonb,'ENABLED') returning id",
                Long.class, tenant, plugin, source, "1".repeat(64), all);
        db.update("insert into skill.plugin_grant(plugin_version_id,grantee_type,grantee_code,capabilities,granted_by)"
                + " values(?,'WORKSPACE','alpha',?::jsonb,'operator'),(?,'WORKSPACE','beta',?::jsonb,'operator')",
                version, all, version, "[" + connection + "]");

        var controller = new McpConnectionController(registry);
        var actor = new Actor(tenant, "reader", Set.of("BUILDER"), Map.of());
        var jwt = Jwt.withTokenValue("verified-scope-fixture").header("alg", "RS256").subject(actor.principalId())
                .claim("tenant_id", actor.tenantId()).claim("authority_mode", "delegated").issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        try {
            var alpha = scopedRead(controller, actor, "alpha", "alpha").path("data");
            assertEquals(1, alpha.path("tools").size());
            assertEquals("echo", alpha.path("tools").get(0).path("toolName").asText());
            assertFalse(alpha.has("baseEndpoint") || alpha.has("endpointProfileRef") || alpha.has("secretConfigured"));
            assertTrue(scopedRead(controller, actor, "beta", "beta").path("data").path("tools").isEmpty());
            assertEquals(403, assertThrows(PlatformException.class, () -> scopedRead(controller, actor, "other", "other")).status());
            assertEquals(403, assertThrows(PlatformException.class, () -> scopedRead(controller, actor, "alpha", "beta")).status());
            db.update("update skill.plugin_grant set status='REVOKED',revoked_at=now(),revoke_reason='fixture'"
                    + " where plugin_version_id=? and grantee_code='alpha'", version);
            assertEquals(403, assertThrows(PlatformException.class, () -> scopedRead(controller, actor, "alpha", "alpha")).status());
        } finally {
            identity(tenant);
        }
    }

    private static JsonNode scopedRead(McpConnectionController controller, Actor actor, String signedApp, String requestedApp) {
        String uri = "/admin/mcp-connections/test/tools";
        var signed = new MockHttpServletRequest("GET", uri);
        signed.addParameter("appCode", signedApp);
        signed.setQueryString("appCode=" + signedApp);
        var route = ConsoleReadRoutes.match("GET", uri);
        var call = ConsoleReadRoutes.call(new ServiceRoutePolicy(), new SubjectKey(actor.tenantId(), actor.principalId()), route, signed);
        var receipt = new VerifiedAuthority(actor, "gateway", call, null, "1", Instant.now(),
                Instant.now().plusSeconds(30), "fixture", null);
        var request = new MockHttpServletRequest("GET", uri);
        request.addParameter("appCode", requestedApp);
        request.setQueryString("appCode=" + requestedApp);
        try (AuthorityContext ignored = ReflectionTestUtils.invokeMethod(AuthorityContext.class, "bind", receipt,
                (java.util.function.Supplier<VerifiedAuthority>) () -> receipt)) {
            return Json.tree(controller.tools("test", true, request));
        }
    }

    private static JsonNode approvedProfile(String endpoint, boolean granted) {
        return Json.tree(Map.ofEntries(Map.entry("profileId", "mcp-local"), Map.entry("profileRev", 3),
                Map.entry("resolutionDigest", "a".repeat(64)), Map.entry("authKind", "NONE"), Map.entry("protocol", "MCP"),
                Map.entry("allowedUses", List.of("read")), Map.entry("grantedUses", granted ? List.of("read") : List.of()),
                Map.entry("operationAllowlist", List.of("tools/list", "tools/call")), Map.entry("endpointPolicy", Map.of()),
                Map.entry("authScheme", Map.of()), Map.entry("identityPolicy", Map.of()), Map.entry("inputContractRefs", List.of()),
                Map.entry("outputContractRefs", List.of()), Map.entry("bindings", List.of(Map.of("bindingId", "r58-local",
                        "bindingRev", 1, "baseEndpoint", endpoint))), Map.entry("grants", granted
                        ? List.of(Map.of("grantee", "skill.mcp__test__echo", "allowedUses", List.of("read"))) : List.of())));
    }

    private static void identity(String tenant) {
        var jwt = Jwt.withTokenValue("fixture-direct-service-context").header("alg", "HS256").subject("operator")
                .claim("tenant_id", tenant).claim("roles", List.of("EDITOR", "ADMIN", "SERVICE"))
                .claim("attributes", Map.of("region", List.of("A"))).claim("token_use", "service")
                .audience(List.of("agent-platform-internal")).issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    private static Map<String, Object> tool(McpConnectionRegistry registry, String name) {
        return ((List<?>) registry.tools("test", true).get("tools")).stream().map(SkillCatalog::object)
                .filter(tool -> name.equals(tool.get("toolName"))).findFirst().orElseThrow();
    }

    private static Map<String, Object> review(Map<String, Object> discovery, Map<String, Object> tool) {
        return Map.of("requestId", "approve-" + discovery.get("batchNo"), "revision", discovery.get("revision"),
                "batchNo", discovery.get("batchNo"), "toolName", tool.get("toolName"), "schemaDigest", tool.get("schemaDigest"));
    }

    private static JsonNode fact(String tenant, long id) {
        return Json.read(db.queryForObject("select result::text from skill.execution_fact where tenant_id=? and call_id=?",
                String.class, tenant, id));
    }

    private static Map<String, Object> execute(SkillExecution execution, SkillClients clients, Map<String, Object> candidate,
            Map<String, Object> args, long call, boolean debug) {
        long versionId = ((Number) candidate.get("skillVersionId")).longValue();
        String code = candidate.get("code").toString();
        String run = "r_r58_" + call;
        String key = "logical-" + call;
        int attempt = 456;
        var registration = new LinkedHashMap<String, Object>(Map.of("skill_version_id", versionId, "skill_code", code,
                "args_digest", Digest.sha256(Json.canonical(args)), "runId", run, "node_instance_id", 123,
                "attempt_id", attempt, "trigger_type", debug ? "DEBUG" : "TASK", "idempotency_key", key, "claimed", true));
        if (debug) {
            registration.put("controlled_draft_skill_version_id", versionId);
            registration.put("controlled_draft_skill_digest", candidate.get("sha256"));
        }
        String base = "http://fixture-engine/internal/tool-calls/" + call;
        when(clients.get(base)).thenReturn(Json.tree(registration));
        when(clients.post(eq(base + "/claim"), anyMap())).thenReturn(Json.tree(registration));
        when(clients.post(eq(base + "/submitted"), anyMap())).thenReturn(Json.tree(Map.of("submitted", true)));
        when(clients.post(eq(base + "/fact"), anyMap())).thenReturn(Json.tree(Map.of("accepted", true)));
        return execution.execute(code, Map.of("callId", call, "runId", run, "skillVersionId", versionId,
                "attemptId", attempt, "leaseOwner", "generation", "nodeInstanceId", 123, "arguments", args, "idempotencyKey", key));
    }
}
