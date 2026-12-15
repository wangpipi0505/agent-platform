package cn.agentplatform.app.application;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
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

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "AGENT_DB_PASSWORD", matches = ".+")
class AppBuiltinDraftPostgresTest {
    private static final String SKILL = "document";
    private static final String ORIGIN = "http://127.0.0.1:1";
    private static JdbcTemplate db;
    private static DataSourceTransactionManager transactions;

    private AppService apps;
    private String tenant;
    private String app;
    private int directoryVersion;
    private int directoryReads;
    private boolean emergency;
    private boolean unavailable;

    @BeforeAll
    static void database() {
        var source = new DriverManagerDataSource(TestDatabase.url(), TestDatabase.user(), TestDatabase.password());
        Flyway.configure().dataSource(source).schemas("app").defaultSchema("app")
                .locations("classpath:db/migration").load().migrate();
        db = new JdbcTemplate(source);
        transactions = new DataSourceTransactionManager(source);
    }

    @BeforeEach
    void fixture() {
        tenant = "builtin-" + UUID.randomUUID();
        app = "pilot";
        directoryVersion = 1;
        actor(tenant, "editor");
        apps = new AppService(db, transactions, ORIGIN, ORIGIN, ORIGIN, ORIGIN) {
            @Override public Map<String, Object> remote(String origin, String path) {
                if (path.equals("/internal/skills/builtin?appCode=" + app)) {
                    directoryReads++;
                    if (unavailable) throw new PlatformException(502, "DEPENDENCY_UNAVAILABLE", "fixture unavailable");
                    return Map.of("appCode", app, "entries", List.of(Map.of("skillCode", SKILL,
                            "skillVersion", directoryVersion, "skillVersionId", 50 + directoryVersion,
                            "skillSha256", skillSha(directoryVersion), "displayOrder", 0, "revision", directoryVersion,
                            "enabled", !emergency)));
                }
                if (path.equals("/internal/skills/" + SKILL))
                    return Map.of("status", "PUBLISHED", "versions", List.of(skillVersion(1), skillVersion(2)));
                if (path.equals("/internal/skills/" + SKILL + "?version=" + directoryVersion + "&requireRegistered=true&view=publication")) {
                    var version = new java.util.LinkedHashMap<>(skillVersion(directoryVersion));
                    version.put("code", SKILL);
                    version.put("registered", true);
                    return version;
                }
                if (path.equals("/internal/model-entries/1"))
                    return Map.of("id", 1, "provider", Map.of("status", "ENABLED"));
                if (path.startsWith("/internal/evaluations/accepted?")) return evidence(get(app));
                throw new AssertionError(path);
            }

            @Override public Map<String, Object> remotePost(String origin, String path, Map<String, Object> request) {
                if (path.equals("/internal/model-bindings/freeze")) {
                    var entry = Map.of("id", 1, "capabilities", List.of("tools"));
                    return Map.of("bindingId", 7, "entry", entry, "sha256", Digest.sha256(Json.canonical(entry)));
                }
                if (path.equals("/internal/model-bindings/validate")) return Map.of("valid", true);
                throw new AssertionError(path);
            }
        };
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void createAndRefreshAreScopedAndAnUnavailableDirectoryDoesNotBlockOrdinaryDrafts() {
        apps.builtinPilot(tenant, app);
        var pilot = create(app);
        assertThat(Json.tree(pilot).at("/config/builtinSkillRefs/0/version").intValue()).isEqualTo(1);
        assertThat(directoryReads).isEqualTo(1);
        unavailable = true;
        var ordinary = create("ordinary");
        assertThat(config(ordinary)).doesNotContainKey(AppBuiltinSkills.REFS);
        save("ordinary", ordinary, Map.of("systemPrompt", "local"));
        actor("another-tenant", "editor");
        var otherTenant = create(app);
        assertThat(config(save(app, otherTenant, Map.of("systemPrompt", "isolated"))))
                .doesNotContainKey(AppBuiltinSkills.REFS);
        assertThat(directoryReads).isEqualTo(1);
        actor(tenant, "editor");
        assertCode("DEPENDENCY_UNAVAILABLE", () -> save(app, pilot, Map.of("systemPrompt", "blocked")));
        assertThat(apps.get(app).get("draftRev")).isEqualTo(pilot.get("draftRev"));
    }

    @Test
    void rejectsForgedFieldsAndVersionConflictsWithoutChangingTheDraft() {
        apps.builtinPilot(tenant, app);
        var first = create(app);
        assertCode("BUILTIN_SKILL_FIELDS_READ_ONLY",
                () -> save(app, first, Map.of("builtinSkillRefs", List.of())));
        assertCode("BUILTIN_SKILL_FIELDS_READ_ONLY",
                () -> save(app, first, Map.of("builtinOrigins", List.of())));
        assertCode("SKILL_VERSION_CONFLICT", () -> save(app, first,
                Map.of("skillRefs", List.of(Map.of("code", SKILL, "version", 2)))));
        assertThat(apps.get(app).get("candidateSha256")).isEqualTo(first.get("candidateSha256"));
    }

    @Test
    void disableReplayAuditAndPlatformEmergencyDoNotChangeThePinnedDraftVersion() {
        apps.builtinPilot(tenant, app);
        var original = create(app);
        directoryVersion = 2;
        var disable = action("one", "disable");
        var stopped = apps.builtinSkillRefs(app, disable);
        assertThat(Json.tree(apps.get(app)).at("/config/builtinSkillRefs/0/version").intValue()).isEqualTo(1);
        assertThat(stopped.get("draftRev")).isEqualTo(2L);
        assertThat(Json.canonical(apps.builtinSkillRefs(app, disable))).isEqualTo(Json.canonical(stopped));
        assertCode("BUILTIN_REQUEST_CONFLICT", () -> apps.builtinSkillRefs(app, action("one", "enable")));
        actor(tenant, "another");
        assertCode("BUILTIN_REQUEST_CONFLICT", () -> apps.builtinSkillRefs(app, disable));
        actor(tenant, "editor");
        var refreshed = save(app, apps.get(app), Map.of("systemPrompt", "new"));
        var first = Json.tree(refreshed).at("/config/builtinSkillRefs/0");
        assertThat(first.path("version").intValue()).isEqualTo(2);
        assertThat(first.path("disabledReason").asText()).isEqualTo("operator decision");
        assertThat(first.path("disabledBy").asText()).isEqualTo("editor");
        assertThat(first.path("disabledDraftRev").longValue()).isEqualTo(2L);
        assertThat(refreshed.get("candidateSha256")).isNotEqualTo(original.get("candidateSha256"));
        emergency = true;
        assertCode("BUILTIN_SKILL_PLATFORM_DISABLED", () -> apps.builtinSkillRefs(app, action("two", "enable")));
        assertThat(db.queryForObject("select count(*) from app.lifecycle_log where tenant_id=? and app_code=?"
                + " and action='BUILTIN_SKILL_STATE'", Integer.class, tenant, app)).isEqualTo(1);
        emergency = false;
        apps.builtinSkillRefs(app, action("three", "enable"));
        assertThat(Json.tree(apps.get(app)).at("/config/builtinSkillRefs/0/disabledReason").isMissingNode()).isTrue();
    }

    @Test
    void evaluationAndCommitUseIdenticalFrozenDependenciesWhileCopyAndRestoreKeepTheirScopes() {
        apps.builtinPilot(tenant, app);
        var initial = create(app);
        var candidate = save(app, initial, Map.of("systemPrompt", "first", "modelBinding", Map.of("modelEntryId", 1),
                "skillRefs", List.of(Map.of("code", SKILL, "version", 1))));
        var evaluated = apps.frozenCandidate(app, ((Number) candidate.get("draftRev")).longValue(),
                candidate.get("candidateSha256").toString());
        var frozen = Json.tree(evaluated).at("/dependencyVersions/skillRefs");
        assertThat(frozen.size()).isEqualTo(1);
        assertThat(frozen.get(0).path("origins").size()).isEqualTo(2);
        var precheck = precheck();
        directoryVersion = 2;
        apps.commit(app, Map.of("precheckId", precheck.get("precheckId"), "draftRev", precheck.get("draftRev"),
                "candidateSha256", precheck.get("candidateSha256"), "idempotencyRequestNo", "same-candidate"));
        var published = Json.tree(apps.version(app, 1));
        assertThat(published.at("/dependencyVersions/skillRefs")).isEqualTo(frozen);
        assertThat(published.path("builtinOrigins")).isEqualTo(Json.tree(evaluated).path("builtinOrigins"));
        assertThat(db.queryForList("select skill_version from app.skill_reference where tenant_id=? and app_code=?"
                + " and app_version_no=1 and skill_code=?", Integer.class, tenant, app, SKILL)).containsExactly(1);
        var copied = apps.copy(app, Map.of("code", "ordinary", "name", "copy"));
        assertThat(config(copied)).doesNotContainKey(AppBuiltinSkills.REFS).containsKey("skillRefs");

        // Remove the explicit v1 selection before refreshing the draft to the directory's v2.
        var newer = save(app, apps.get(app), Map.of("systemPrompt", "changed"));
        assertThat(Json.tree(newer).at("/config/builtinSkillRefs/0/version").intValue()).isEqualTo(2);
        assertCode("SKILL_VERSION_CONFLICT",
                () -> apps.restoreVersion(app, 1, Map.of("draftRev", newer.get("draftRev"))));
        assertThat(Json.tree(apps.version(app, 1))).isEqualTo(published);
        assertThat(apps.get(app).get("candidateSha256")).isEqualTo(newer.get("candidateSha256"));
    }

    @Test
    void restoreFromLegacyVersionUsesCurrentDirectoryAndRetainsAnExplicitAppDisable() {
        var initial = create(app);
        var legacy = save(app, initial, Map.of("systemPrompt", "legacy", "modelBinding", Map.of("modelEntryId", 1)));
        var precheck = precheck();
        apps.commit(app, Map.of("precheckId", precheck.get("precheckId"), "draftRev", precheck.get("draftRev"),
                "candidateSha256", precheck.get("candidateSha256"), "idempotencyRequestNo", "legacy-first"));
        var original = Json.tree(apps.version(app, 1));
        assertThat(original.path("builtinOrigins").isMissingNode()).isTrue();
        assertThat(original.path("candidateSha256").asText()).isEqualTo(legacy.get("candidateSha256"));
        apps.builtinPilot(tenant, app);
        save(app, apps.get(app), Map.of("systemPrompt", "updated"));
        apps.builtinSkillRefs(app, action("legacy-stop", "disable"));
        directoryVersion = 2;
        var restored = apps.restoreVersion(app, 1, Map.of("draftRev", apps.get(app).get("draftRev")));
        assertThat(config(restored)).containsEntry("systemPrompt", "legacy");
        var reference = Json.tree(restored).at("/config/builtinSkillRefs/0");
        assertThat(reference.path("version").intValue()).isEqualTo(2);
        assertThat(reference.path("disabledReason").asText()).isEqualTo("operator decision");
        assertThat(Json.tree(apps.version(app, 1))).isEqualTo(original);
    }

    private Map<String, Object> create(String code) {
        return apps.create(Map.of("code", code, "type", "CHAT", "name", code));
    }

    private Map<String, Object> precheck() {
        var result = apps.precheck(app);
        assertThat(result.get("passed")).as("publish checks %s", result.get("report")).isEqualTo(true);
        return result;
    }

    private Map<String, Object> save(String code, Map<String, Object> old, Map<String, Object> config) {
        return apps.save(code, Map.of("draftRev", old.get("draftRev"), "config", config), false);
    }

    private static Map<String, Object> config(Map<String, Object> app) {
        return AppService.object(app.get("config"));
    }

    private static Map<String, Object> action(String id, String action) {
        return Map.of("requestId", id, "skillCode", SKILL, "action", action, "reason", "operator decision");
    }

    private static Map<String, Object> skillVersion(int number) {
        return Map.of("versionNo", number, "skillVersionId", 50 + number, "sha256", skillSha(number),
                "status", number == 1 ? "ARCHIVED" : "PUBLISHED",
                "guard", Map.of(), "inputSchema", Map.of("type", "object"), "outputSchema", Map.of("type", "object"));
    }

    private static String skillSha(int version) {
        return Digest.sha256(SKILL + ":" + version);
    }

    private static void actor(String tenant, String subject) {
        var jwt = Jwt.withTokenValue("test-subject").header("alg", "HS256").subject(subject)
                .claim("tenant_id", tenant).claim("roles", List.of("EDITOR", "ADMIN"))
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(120)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    private Map<String, Object> evidence(Map<String, Object> current) {
        var proof = new LinkedHashMap<String, Object>();
        proof.put("schemaVersion", 2);
        proof.put("scope", "PLATFORM_PARTICIPANT_MODES_AND_DATASET_IDENTITY");
        proof.put("externalTruth", "NOT_ASSESSED");
        proof.put("caseSourcesSha256", Digest.sha256("fixture-sources"));
        proof.put("tenantId", tenant);
        proof.put("appCode", app);
        proof.put("draftRev", current.get("draftRev"));
        proof.put("candidateSha256", current.get("candidateSha256"));
        proof.put("candidateSemanticDigest", current.get("semanticDigest"));
        proof.put("evalReportId", "fixture-report");
        proof.put("datasetVersion", "builtin-draft-fixture-v1");
        proof.put("datasetSha256", Digest.sha256("fixture-dataset"));
        proof.put("environment", "REAL");
        proof.put("qualityAccepted", true);
        proof.put("status", "ACCEPTED");
        proof.put("evidenceSha256", Digest.sha256(Json.canonical(proof)));
        return Map.of("publicationEvidence", proof);
    }

    private static void assertCode(String code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(PlatformException.class,
                failure -> assertThat(failure.code()).isEqualTo(code));
    }
}
