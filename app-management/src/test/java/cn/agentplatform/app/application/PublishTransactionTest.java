package cn.agentplatform.app.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.*;
import cn.agentplatform.common.authority.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/**
 * Runs only against the explicitly provisioned independent PostgreSQL instance; never substitutes
 * an in-memory DB.
 */
@EnabledIfEnvironmentVariable(named = "AGENT_DB_PASSWORD", matches = ".+")
class PublishTransactionTest {
    static JdbcTemplate db;
    static AppService apps;
    static String previousDir;
    static String previousKey;
    static String previousSecret;
    static java.nio.file.Path secretDir;
    String code;

    @BeforeAll
    static void database() {
        // 模型冻结出站（/internal/model-bindings/freeze）走 ServiceTokens 自签（LEGACY dev-hmac），
        // 需要 ≥32 字符 JWT 密钥；与 EvaluationEnvironmentGateTest 同约定给固定测试密钥（可被
        // AGENT_JWT_SECRET 覆盖），restoreSecrets 统一恢复，不改任何断言。
        previousSecret = System.getProperty("agent.jwt.secret");
        if (System.getenv("AGENT_JWT_SECRET") == null || System.getenv("AGENT_JWT_SECRET").isBlank())
            System.setProperty("agent.jwt.secret", "publish-transaction-independent-key-0123456789abcdef");
        // 模型冻结出站走 ServiceTokens.issue：要求 deployment 已注册。历史全量回归靠同 fork 中
        // 先执行的类（如 EvaluationEnvironmentGateTest）顺带注册 dev-hmac，类顺序/选择变化即暴露。
        // 显式注册，与 EvaluationEnvironmentGateTest 同约定；restoreSecrets 后各后续类自注册。
        cn.agentplatform.common.SecurityConfiguration.bindDeployment(
                new org.springframework.mock.env.MockEnvironment()
                        .withProperty("agent.security.mode", "dev-hmac")
                        .withProperty("agent.security.service-id", "app")
                        .withProperty("agent.dev-auth", "true")
                        .withProperty("server.address", "127.0.0.1"));
        var ds =
                new DriverManagerDataSource(
                        TestDatabase.url(),
                        TestDatabase.user(),
                        TestDatabase.password());
        Flyway.configure()
                .dataSource(ds)
                .schemas("app")
                .defaultSchema("app")
                .locations("classpath:db/migration")
                .load()
                .migrate();
        db = new JdbcTemplate(ds);
        apps =
                new AppService(
                        db,
                        new DataSourceTransactionManager(ds),
                        "http://127.0.0.1:1",
                        "http://127.0.0.1:1",
                        "http://127.0.0.1:1",
                        "http://127.0.0.1:1");
        previousDir = System.getProperty("agent.secret.dir");
        previousKey = System.getProperty("agent.master.key");
        try {
            secretDir = java.nio.file.Files.createTempDirectory("publish-tx-secret");
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("test secret directory unavailable", ex);
        }
        System.setProperty("agent.secret.dir", secretDir.toString());
        System.setProperty("agent.master.key", "0123456789abcdef0123456789abcdef");
    }

    @AfterAll
    static void restoreSecrets() throws java.io.IOException {
        restore("agent.secret.dir", previousDir);
        restore("agent.master.key", previousKey);
        if (previousSecret == null) System.clearProperty("agent.jwt.secret");
        else System.setProperty("agent.jwt.secret", previousSecret);
        try (var paths = java.nio.file.Files.walk(secretDir)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private static void restore(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }

    static void actor(String tenant) {
        var jwt =
                Jwt.withTokenValue("test-verified")
                        .header("alg", "HS256")
                        .subject("publisher")
                        .claim("tenant_id", tenant)
                        .claim("roles", List.of("EDITOR", "ADMIN"))
                        .issuedAt(Instant.now())
                        .expiresAt(Instant.now().plusSeconds(120))
                        .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @BeforeEach
    void create() {
        actor("application-tests");
        code = "test_" + UUID.randomUUID().toString().replace("-", "");
        apps.create(Map.of("code", code, "name", "发布事务测试", "type", "FLOW"));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    Map<String, Object> permit() {
        var app = apps.get(code);
        String pc = "pc_" + UUID.randomUUID();
        String sourceReport = "fixture-" + pc;
        String sha = app.get("candidateSha256").toString();
        long rev = ((Number) app.get("draftRev")).longValue();
        db.update(
                "insert into"
                    + " app.publish_report(tenant_id,id,app_draft_id,app_code,draft_rev,candidate_sha256,eval_report_id,checks,passed,expires_at)"
                    + " values(?,?,(select id from app.app_draft where tenant_id=? and"
                    + " app_code=?),?,?,?,?,?::jsonb,true,now()+interval '10 minutes')",
                "application-tests",
                pc,
                "application-tests",
                code,
                code,
                rev,
                sha,
                sourceReport,
                fixtureEnvironmentChecks(app, "application-tests", sourceReport));
        return Map.of(
                "precheckId",
                pc,
                "draftRev",
                rev,
                "candidateSha256",
                sha,
                "idempotencyRequestNo",
                "req-1");
    }

    @Test
    void candidateAndPublishedVersionUseIdenticalFrozenModels() throws Exception {
        var hits = new java.util.concurrent.atomic.AtomicInteger();
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/internal/model-bindings/freeze",
                e -> {
                    int n = hits.incrementAndGet();
                    byte[] bytes =
                            Json.write(
                                            Map.of(
                                                    "data",
                                                    Map.of(
                                                            "modelEntryId",
                                                            41,
                                                            "bindingId",
                                                            n,
                                                            "sha256",
                                                            "freeze-" + n,
                                                            "entry",
                                                            Map.of(
                                                                    "id",
                                                                    41,
                                                                    "modelName",
                                                                    "original"))))
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    e.getResponseHeaders().set("Content-Type", "application/json");
                    e.sendResponseHeaders(200, bytes.length);
                    e.getResponseBody().write(bytes);
                    e.close();
                });
        server.createContext(
                "/internal/model-bindings/validate",
                e -> {
                    byte[] bytes = "{\"data\":{\"valid\":true}}".getBytes();
                    e.getResponseHeaders().set("Content-Type", "application/json");
                    e.sendResponseHeaders(200, bytes.length);
                    e.getResponseBody().write(bytes);
                    e.close();
                });
        server.start();
        try {
            var ds = db.getDataSource();
            var instance =
                    new AppService(
                            db,
                            new DataSourceTransactionManager(ds),
                            "http://127.0.0.1:1",
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            "http://127.0.0.1:1",
                            "http://127.0.0.1:1");
            instance.save(
                    code,
                    Map.of(
                            "draftRev",
                            1,
                            "config",
                            Map.of("modelBinding", Map.of("modelEntryId", 41))),
                    false);
            var app = instance.get(code);
            long rev = ((Number) app.get("draftRev")).longValue();
            String hash = app.get("candidateSha256").toString();
            var candidate = instance.frozenCandidate(code, rev, hash);
            var second = instance.frozenCandidate(code, rev, hash);
            assertNotNull(candidate.get("dependencyVersions"));
            assertEquals(candidate.get("dependencyVersions"), second.get("dependencyVersions"));
            assertEquals(1, hits.get());
            var request = permit();
            db.update(
                    "update app.publish_report set model_refs=?::jsonb where tenant_id=? and id=?",
                    Json.write(
                            AppService.object(candidate.get("dependencyVersions"))
                                    .get("modelRefs")),
                    "application-tests",
                    request.get("precheckId"));
            db.update(
                    "update app.publish_report set model_refs='[]' where tenant_id=? and id=?",
                    "application-tests",
                    request.get("precheckId"));
            assertThrows(PlatformException.class, () -> instance.commit(code, request));
            assertTrue(instance.versions(code).isEmpty());
            db.update(
                    "update app.publish_report set model_refs=?::jsonb where tenant_id=? and id=?",
                    Json.write(
                            AppService.object(candidate.get("dependencyVersions"))
                                    .get("modelRefs")),
                    "application-tests",
                    request.get("precheckId"));
            instance.commit(code, request);
            assertEquals(
                    candidate.get("dependencyVersions"),
                    instance.version(code, 1).get("dependencyVersions"));
            // The original frozen model is now unavailable through the second service's model endpoint.
            assertEquals("ROLLBACK_DEPENDENCY_UNAVAILABLE", assertThrows(PlatformException.class,
                    () -> apps.lifecycle(code, "rollback", Map.of("versionNo", 1))).code());
            assertEquals(1, ((Number) apps.get(code).get("currentVersionNo")).intValue());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void draftStoredSeparatelyWithRealIdentity() {
        var app = apps.get(code);
        assertTrue(((Number) app.get("id")).longValue() > 0);
        assertTrue(((Number) app.get("draftId")).longValue() > 0);
        assertEquals(
                1,
                db.queryForObject(
                        "select count(*) from app.app_draft where tenant_id=? and app_id=? and"
                                + " app_code=?",
                        Integer.class,
                        "application-tests",
                        app.get("id"),
                        code));
    }

    @Test
    void inputDefaultsNamedModelEntryIdAreNotModelBindings() {
        var inputs =
                List.of(Map.of("name", "payload", "defaultValue", Map.of("modelEntryId", 999999)));
        apps.save(code, Map.of("draftRev", 1, "config", Map.of("inputs", inputs)), false);
        var app = apps.get(code);
        var snapshot =
                apps.frozenCandidate(
                        code,
                        ((Number) app.get("draftRev")).longValue(),
                        app.get("candidateSha256").toString());
        assertEquals(
                List.of(), AppService.object(snapshot.get("dependencyVersions")).get("modelRefs"));
    }

    @Test
    void staleDraftNeverPublishes() {
        var request = permit();
        apps.save(code, Map.of("draftRev", 1, "config", Map.of("changed", true)), false);
        assertThrows(PlatformException.class, () -> apps.commit(code, request));
        assertTrue(apps.versions(code).isEmpty());
    }

    @Test
    void committedOperationCanBeReadAfterRollbackWithoutMovingThePointer() throws Exception {
        var v1 = permit();
        apps.commit(code, v1);
        apps.metadata(code, Map.of("draftRev", 1, "name", "第二版"));
        var v2 = new HashMap<>(permit());
        v2.put("idempotencyRequestNo", "second");
        apps.commit(code, v2);
        apps.lifecycle(code, "rollback", Map.of("versionNo", 1, "expectedCurrentVersionNo", 2));
        var controller = new cn.agentplatform.app.api.AppController(apps, new TemplateService(db),
            new AuthorityProperties("test", "app", null, null, null, null, null, false, null));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/admin/apps/" + code + "/publish/operation").param("requestNo", "second"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.versionNo").value(2))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.currentVersionNo").value(1))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.status").value("COMMITTED"));
        assertEquals(1, apps.get(code).get("currentVersionNo"));
        assertEquals(2, apps.versions(code).size());
    }

    @Test
    void scopedBuilderCanRestoreAndReadReceiptsButCannotAuthorizeRelease() {
        var request = permit();
        apps.commit(code, request);
        var current = apps.metadata(code, Map.of("draftRev", 1, "name", "新草稿"));
        var controller = new cn.agentplatform.app.api.AppController(apps, new TemplateService(db),
            new AuthorityProperties("iam", "app", null, null, null, null, null, false, null), new PlatformAccessService(db));
        db.update("""
            insert into app.platform_user_role(tenant_id,subject,platform_role,app_scope,granted_by)
            values ('application-tests','publisher','BUILDER',?::jsonb,'test')
            """, Json.write(List.of(code)));
        try {
            controller.restoreVersion(code, 1, Map.of("draftRev", current.get("draftRev")));
            controller.publicationOperation(code, "req-1");
            assertEquals("PLATFORM_CAPABILITY_DENIED", assertThrows(PlatformException.class, () -> controller.commit(code, request)).code());
            assertEquals("PLATFORM_CAPABILITY_DENIED", assertThrows(PlatformException.class,
                () -> controller.restoreVersion("outside", 1, Map.of("draftRev", 1))).code());
            assertEquals("PLATFORM_CAPABILITY_DENIED", assertThrows(PlatformException.class,
                () -> controller.publicationOperation("outside", "req-1")).code());
            assertEquals(1, apps.get(code).get("currentVersionNo"));
            assertEquals(1, apps.versions(code).size());
        } finally {
            db.update("delete from app.platform_user_role where tenant_id=? and subject=? and platform_role='BUILDER'",
                "application-tests", "publisher");
        }
    }

    @Test
    void sameAndDifferentRequestNumbersReuseCandidate() {
        var request = permit();
        assertEquals(1, apps.commit(code, request).get("versionNo"));
        assertEquals(1, apps.commit(code, request).get("versionNo"));
        var other = new HashMap<>(request);
        other.put("idempotencyRequestNo", "req-2");
        assertEquals(1, apps.commit(code, other).get("versionNo"));
        assertEquals(1, apps.versions(code).size());
        assertEquals(
                2,
                db.queryForObject(
                        "select count(*) from app.publish_commit where tenant_id=? and app_code=?",
                        Integer.class,
                        "application-tests",
                        code));
    }

    @Test
    void tenantCannotReadOrPublishAnotherTenantDraft() {
        var request = permit();
        actor("other-tests");
        assertThrows(PlatformException.class, () -> apps.get(code));
        assertThrows(PlatformException.class, () -> apps.commit(code, request));
    }

    @Test
    void layoutOnlyEditKeepsRevisionAndDigest() {
        var old = apps.get(code);
        var now =
                apps.save(
                        code,
                        Map.of("draftRev", 1, "definition", Map.of(), "layout", Map.of("x", 123)),
                        true);
        assertEquals(old.get("draftRev"), now.get("draftRev"));
        assertEquals(old.get("candidateSha256"), now.get("candidateSha256"));
    }

    @Test
    void commitRejectsPrecheckTakenBeforeManifestWasCreated() {
        var request = permit();
        var payload = Map.of("metadata", Map.of("name","fixture"), "model",Map.of(),
                "skills",Map.of(), "contextPolicy",Map.of(), "permission",Map.of());
        var json = Json.write(payload);
        new cn.agentplatform.app.infra.WorkspaceManifestRepository(db).insert(
                Actor.current(), code, 1, json, Digest.sha256(json));
        var rejected = assertThrows(PlatformException.class, () -> apps.commit(code,request));
        assertEquals("PRECHECK_INVALID",rejected.code());
        assertNull(apps.get(code).get("currentVersionNo"));
    }

    @Test
    void flowWorkspaceRejectsConcurrentLayoutEvenWhenSemanticRevisionIsUnchanged() {
        var before = apps.get(code);
        var firstLayout = Map.of("start", Map.of("x", 36, "y", 80));
        apps.save(code, Map.of("draftRev", before.get("draftRev"), "definition", before.get("definition"),
                "expectedLayout", before.get("layout"), "layout", firstLayout), true);
        var stale = assertThrows(PlatformException.class, () -> apps.save(code,
                Map.of("draftRev", before.get("draftRev"), "definition", before.get("definition"),
                        "expectedLayout", before.get("layout"), "layout", Map.of()), true));
        assertEquals("DRAFT_CONFLICT", stale.code());
        assertEquals(firstLayout, apps.get(code).get("layout"));
        assertEquals(before.get("candidateSha256"), apps.get(code).get("candidateSha256"));
    }

    @Test
    void failedReferenceWriteRollsBackVersionAndPointer() {
        apps.save(
                code,
                Map.of(
                        "draftRev",
                        1,
                        "config",
                        Map.of(
                                "skillRefs",
                                List.of(Map.of("code", "broken", "version", "not-a-number")))),
                false);
        var request = permit();
        assertThrows(PlatformException.class, () -> apps.commit(code, request));
        assertTrue(apps.versions(code).isEmpty());
        assertNull(apps.get(code).get("currentVersionNo"));
        assertEquals(
                0,
                db.queryForObject(
                        "select count(*) from app.publish_commit where tenant_id=? and app_code=?",
                        Integer.class,
                        "application-tests",
                        code));
    }

    @Test
    void integrationSecretOnlyShownOnceAndRevocationPersists() {
        apps.commit(code, permit());
        var service = fixtureService();
        var issued =
                service.issue(
                        code,
                        Map.of(
                                "bizSystemCode",
                                "partner",
                                "allowedOrigins",
                                List.of("https://partner.example"),
                                "claimLimits",
                                Map.of(
                                        "principalIds",
                                        List.of("alice"),
                                        "roles",
                                        List.of("operator"),
                                        "attributes",
                                        Map.of("region", List.of("A")))));
        assertNotNull(issued.get("secretOnce"));
        assertFalse(issued.containsKey("secretRef"));
        var publicValue = service.get(code, "partner", false);
        assertFalse(publicValue.containsKey("secretOnce"));
        assertFalse(publicValue.containsKey("secretRef"));
        var internal = service.get(code, "partner", true);
        assertEquals(
                issued.get("secretOnce"),
                SecretVault.resolve(internal.get("secretRef").toString()));
        assertEquals("REVOKED", service.revoke(code, "partner").get("status"));
    }

    @Test
    void globalCredentialLookupRequiresDedicatedGatewayIdentity() {
        apps.commit(code, permit());
        var service = fixtureService();
        var issued =
                service.issue(
                        code,
                        Map.of(
                                "bizSystemCode",
                                "gateway-test",
                                "allowedOrigins",
                                List.of("https://partner.example"),
                                "claimLimits",
                                Map.of(
                                        "principalIds",
                                        List.of("alice"),
                                        "roles",
                                        List.of("operator"),
                                        "attributes",
                                        Map.of())));
        long id = ((Number) issued.get("id")).longValue();
        assertTrue(issued.get("apiKeyOnce").toString().startsWith(id + ":"));
        assertThrows(PlatformException.class, () -> service.authenticate(id));
        assertThrows(PlatformException.class, () -> service.origins("https://partner.example"));
        var jwt =
                Jwt.withTokenValue("gateway-verified-test")
                        .header("alg", "HS256")
                        .subject("_gateway")
                        .claim("tenant_id", "_gateway")
                        .claim("roles", List.of("SERVICE", "GATEWAY_AUTH"))
                        .issuedAt(Instant.now())
                        .expiresAt(Instant.now().plusSeconds(120))
                        .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        assertEquals("application-tests", service.authenticate(id).get("tenantId"));
        assertEquals(true, service.origins("https://partner.example").get("allowed"));
        assertEquals(
                false,
                service.origins("https://unregistered-" + UUID.randomUUID() + ".example")
                        .get("allowed"));
        assertThrows(PlatformException.class, () -> service.get(code, "gateway-test", true));
    }

    @Test
    void explicitHistoryVersionCannotBypassDisabledApplication() {
        apps.commit(code, permit());
        var controller = new cn.agentplatform.app.api.AppController(apps, new TemplateService(db),
                new cn.agentplatform.common.authority.AuthorityProperties("test", "app", null, null, null, null, null, false, null));
        assertNotNull(controller.version(code, 1));
        apps.lifecycle(code, "disable", Map.of());
        assertThrows(PlatformException.class, () -> controller.version(code, 1));
        assertNotNull(apps.version(code, 1));
        apps.lifecycle(code, "archive", Map.of());
        assertThrows(PlatformException.class, () -> controller.version(code, 1));
    }

    @Test
    void publishedInputDeclarationsComeOnlyFromExactPublishedVersion() {
        var inputs = List.of(Map.of("name", "question", "type", "string", "required", true));
        apps.save(code, Map.of("draftRev", 1, "definition", Map.of("inputs", inputs)), true);
        apps.commit(code, permit());
        var result = apps.publishedInputs(code, null);
        assertEquals(inputs, result.get("inputs"));
        assertEquals(1, result.get("versionNo"));
        assertEquals(apps.version(code,1).get("name"), result.get("name"));
        assertFalse(result.containsKey("dependencyVersions"));
        apps.save(
                code,
                Map.of(
                        "draftRev",
                        2,
                        "config",
                        Map.of("inputs", List.of(Map.of("name", "unpublished")))),
                false);
        assertEquals(inputs, apps.publishedInputs(code, null).get("inputs"));
        assertEquals(1, apps.published(code).get("versionNo"));
        apps.lifecycle(code, "rollback", Map.of("versionNo", 1));
        apps.lifecycle(code, "disable", Map.of());
        assertThrows(PlatformException.class, () -> apps.publishedInputs(code, 1));
    }

    @Test
    void rollbackRechecksDeploymentTargetAndFrozenEvaluation() {
        apps.commit(code,permit());
        apps.publicationTarget("NON_PRODUCTION");
        try {
            assertEquals("EVALUATION_ENVIRONMENT_BLOCKED",assertThrows(PlatformException.class,
                () -> apps.lifecycle(code, "rollback", Map.of("versionNo",1))).code());
        } finally { apps.publicationTarget("PRODUCTION"); }
        db.update("""
            insert into app.app_version(tenant_id, app_id, app_draft_id, app_code, version_no, draft_rev,
                candidate_sha256,snapshot,eval_report_id,published_by)
            select tenant_id,app_id,app_draft_id,app_code,2,2,?,snapshot-'publicationEvidence',
                eval_report_id,published_by from app.app_version where tenant_id=? and app_code=? and version_no=1
            """, Digest.sha256("historical"), "application-tests",code);
        assertEquals("EVALUATION_ENVIRONMENT_BLOCKED",assertThrows(PlatformException.class,
            () -> apps.lifecycle(code, "rollback", Map.of("versionNo",2))).code());
    }

    @Test
    void restoringHistoryChecksDraftRevisionAndKeepsTheOnlineVersion() {
        apps.commit(code,permit());
        var current=apps.metadata(code,Map.of("draftRev",1,"name","新版草稿"));
        var controller=new cn.agentplatform.app.api.AppController(apps,new TemplateService(db),
            new cn.agentplatform.common.authority.AuthorityProperties("test","app",null,null,null,null,null,false,null));
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        assertDoesNotThrow(() -> mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .post("/admin/apps/"+code+"/versions/1/restore").contentType("application/json")
            .content(Json.write(Map.of("draftRev",current.get("draftRev")))))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()));
        var restored=apps.get(code);
        assertEquals("DRAFT_CONFLICT", assertThrows(PlatformException.class, () ->
            apps.restoreVersion(code, 1, Map.of("draftRev",current.get("draftRev")))).code());
        assertEquals("发布事务测试",restored.get("name"));
        assertEquals(1,restored.get("currentVersionNo"));
        assertTrue(((Number)restored.get("draftRev")).longValue()>((Number)current.get("draftRev")).longValue());
    }

    @Test
    void concurrentDistinctRequestsPublishSingleVersion() throws Exception {
        var request = permit();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var latch = new CountDownLatch(1);
            var first =
                    executor.submit(
                            () -> {
                                actor("application-tests");
                                latch.await();
                                try {
                                    return apps.commit(code, request);
                                } finally {
                                    SecurityContextHolder.clearContext();
                                }
                            });
            var second =
                    executor.submit(
                            () -> {
                                actor("application-tests");
                                latch.await();
                                try {
                                    var b = new HashMap<>(request);
                                    b.put("idempotencyRequestNo", "req-2");
                                    return apps.commit(code, b);
                                } finally {
                                    SecurityContextHolder.clearContext();
                                }
                            });
            latch.countDown();
            assertEquals(
                    first.get(10, TimeUnit.SECONDS).get("versionNo"),
                    second.get(10, TimeUnit.SECONDS).get("versionNo"));
        }
        assertEquals(1, apps.versions(code).size());
    }

    /** 此类只验证发布事务/生命周期：显式有限来源夹具绑定本例候选，不能当作真实监控评测证据。 */
    private String fixtureEnvironmentChecks(Map<String, Object> app, String tenantId, String reportId) {
        return Json.write(List.of(Map.of("group", "评测环境", "result", "PASS", "schemaVersion", 1,
                "publicationTarget", "PRODUCTION", "candidateSha256", app.get("candidateSha256"),
                "semanticDigest", app.get("semanticDigest"), "publicationEvidence",
                fixturePublicationEvidence(app, tenantId, reportId))));
    }

    static Map<String, Object> fixturePublicationEvidence(Map<String, Object> app, String tenantId, String reportId) {
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("schemaVersion", 2); evidence.put("scope", "PLATFORM_PARTICIPANT_MODES_AND_DATASET_IDENTITY");
        evidence.put("externalTruth", "NOT_ASSESSED"); evidence.put("caseSourcesSha256", Digest.sha256("finite-producer-sources"));
        evidence.put("tenantId", tenantId); evidence.put("appCode", app.get("code"));
        evidence.put("draftRev", app.get("draftRev")); evidence.put("candidateSha256", app.get("candidateSha256"));
        evidence.put("candidateSemanticDigest", app.get("semanticDigest")); evidence.put("evalReportId", reportId);
        evidence.put("datasetVersion", "PublishTransactionTest-environment-fixture-v1");
        evidence.put("datasetSha256", Digest.sha256(Json.canonical(List.of(Map.of("caseId", "fixture-case", "runMode", "REAL")))));
        evidence.put("environment", "REAL"); evidence.put("qualityAccepted", true); evidence.put("status", "ACCEPTED");
        evidence.put("evidenceSha256", Digest.sha256(Json.canonical(evidence)));
        return evidence;
    }

    /**
     * 测试装配引导：本地直连服务用例不经过 IAM 过滤器，产品仍要求可复核的授权帧。
     * 匿名子类只给 issue/revoke 包一层测试帧，不改产品路径、不改断言、不伪造角色或租户。
     */
    private static IntegrationService fixtureService() {
        return new IntegrationService(db, apps) {
            @Override
            public Map<String, Object> issue(String code, Map<String, Object> body) {
                try (var frame = publishedVersionFrame(code)) {
                    return super.issue(code, body);
                }
            }

            @Override
            public Map<String, Object> revoke(String code, String biz) {
                try (var frame = credentialFrame(code, biz)) {
                    return super.revoke(code, biz);
                }
            }
        };
    }

    /** 与 IntegrationService.requirePublishedVersion 完全同口径：应用当前版本 + 候选摘要。 */
    private static AuthorityContext publishedVersionFrame(String code) {
        var row =
                db.queryForMap(
                        "select a.current_version_no,v.candidate_sha256 from app.application a"
                                + " left join app.app_version v on v.tenant_id=a.tenant_id and v.app_code=a.code"
                                + " and v.version_no=a.current_version_no where a.tenant_id=? and a.code=?",
                        "application-tests",
                        code);
        return frame(
                new ResourceBinding(
                        "app-version",
                        code + "@" + row.get("current_version_no"),
                        row.get("candidate_sha256").toString()));
    }

    /** 与 IntegrationService.requireCredential 完全同口径：凭据 id + 策略版本 + 策略摘要。 */
    private static AuthorityContext credentialFrame(String code, String biz) {
        var row =
                db.queryForMap(
                        "select id,policy_revision,secret_ref,claim_limits,allowed_origins from app.integration_credential"
                                + " where tenant_id=? and app_code=? and biz_system_code=?",
                        "application-tests",
                        code,
                        biz);
        long id = ((Number) row.get("id")).longValue();
        String digest =
                IntegrationClaims.digest(
                        Json.tree(
                                Map.of(
                                        "secretRef", row.get("secret_ref"),
                                        "claimLimits", Json.read(row.get("claim_limits").toString()),
                                        "allowedOrigins",
                                                Json.read(row.get("allowed_origins").toString()))));
        String version =
                Digest.sha256(
                        Json.canonical(
                                Map.of(
                                        "credentialId", id,
                                        "policyVersion", id + ":" + row.get("policy_revision"),
                                        "policyDigest", digest)));
        return frame(new ResourceBinding("integration-credential", Long.toString(id), version));
    }

    private static AuthorityContext frame(ResourceBinding resource) {
        var actor =
                new Actor(
                        "application-tests", "publisher", Set.of("EDITOR", "ADMIN"), Map.of());
        Instant now = Instant.now();
        var call = new ServiceCall("app", "app.integration.local", resource);
        var operation =
                new OperationBinding(
                        "fixture-" + UUID.randomUUID(),
                        "PORTAL",
                        "PORTAL",
                        now,
                        now.plusSeconds(120),
                        null,
                        new SubjectKey(actor.tenantId(), actor.principalId()),
                        resource,
                        "0".repeat(64));
        var verified =
                new VerifiedAuthority(
                        actor,
                        "fixture",
                        call,
                        null,
                        "fixture-v1",
                        now,
                        now.plusSeconds(120),
                        "fixture-decision",
                        operation);
        try {
            Method bind =
                    AuthorityContext.class.getDeclaredMethod(
                            "bind", VerifiedAuthority.class, Supplier.class);
            bind.setAccessible(true);
            Supplier<VerifiedAuthority> refresh = () -> verified;
            return (AuthorityContext) bind.invoke(null, verified, refresh);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("authority fixture unavailable", ex);
        }
    }
}
