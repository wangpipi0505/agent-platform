package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.*;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** An isolated loopback database upgrades from the deployment's V901 skill migration baseline. */
@EnabledIfEnvironmentVariable(named = "AGENT_DB_PASSWORD", matches = ".+")
@TestMethodOrder(OrderAnnotation.class)
class BuiltinSkillCatalogPostgresTest {
    private static final Actor ADMIN = new Actor("builtin-pilot-tenant", "pilot-admin", Set.of("ADMIN"), Map.of());
    private static final Actor OTHER_ADMIN = new Actor("builtin-other-tenant", "other-admin", Set.of("ADMIN"), Map.of());
    private static final Actor EDITOR = new Actor(ADMIN.tenantId(), "pilot-editor", Set.of("EDITOR"), Map.of());
    private static final String APP = "document-assistant";
    private static final String SKILL = "doc_trial";
    private static final String DIGEST_ONE = "1".repeat(64);
    private static final String DIGEST_TWO = "2".repeat(64);
    private static final String DIGEST_DRAFT = "3".repeat(64);
    private static final String DIGEST_OTHER = "4".repeat(64);
    private static final String DIGEST_ARCHIVED = "5".repeat(64);
    private static final String DIGEST_GUIDE = "6".repeat(64);

    private static JdbcTemplate db;
    private static BuiltinSkillCatalog catalog;

    @BeforeAll
    static void migrate() {
        String database = "agent_builtin_27_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String password = System.getenv("AGENT_DB_PASSWORD");
        JdbcTemplate admin = new JdbcTemplate(source("postgres", password));
        admin.execute("create database " + database);
        var source = source(database, password);
        Flyway.configure()
                .dataSource(source)
                .schemas("skill")
                .defaultSchema("skill")
                .locations("classpath:db/migration")
                .target("901")
                .load()
                .migrate();
        db = new JdbcTemplate(source);
        skill(ADMIN, SKILL, "TOOL");
        skill(ADMIN, "guide_trial", "GUIDE");
        skill(OTHER_ADMIN, SKILL, "TOOL");
        version(ADMIN, SKILL, 1, "PUBLISHED", DIGEST_ONE);
        version(ADMIN, SKILL, 2, "DRAFT", DIGEST_TWO);
        version(ADMIN, SKILL, 3, "DRAFT", DIGEST_DRAFT);
        version(ADMIN, SKILL, 4, "ARCHIVED", DIGEST_ARCHIVED);
        version(ADMIN, "guide_trial", 1, "PUBLISHED", DIGEST_GUIDE);
        version(OTHER_ADMIN, SKILL, 1, "PUBLISHED", DIGEST_OTHER);
        var oldToolVersions = db.queryForList("""
                select id,version_no,status,contract::text,sha256,semantic_digest,published_at
                from skill.skill_version where tenant_id=? and skill_code=? order by version_no
                """, ADMIN.tenantId(), SKILL);
        assertEquals("901", latestMigration());
        Flyway.configure()
                .dataSource(source)
                .schemas("skill")
                .defaultSchema("skill")
                .locations("classpath:db/migration")
                .load()
                .migrate();
        assertEquals("902", latestMigration());
        assertEquals(oldToolVersions, db.queryForList("""
                select id,version_no,status,contract::text,sha256,semantic_digest,published_at
                from skill.skill_version where tenant_id=? and skill_code=? order by version_no
                """, ADMIN.tenantId(), SKILL));
        catalog = new BuiltinSkillCatalog(db, new DataSourceTransactionManager(source));
        assertEquals(database, db.queryForObject("select current_database()", String.class));
    }

    private static DriverManagerDataSource source(String name, String password) {
        return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:25432/" + name, "agent_v12", password);
    }

    private static void skill(Actor owner, String code, String kind) {
        db.update("insert into skill.skill(tenant_id,code,name,kind,status) values(?,?,?,?,'PUBLISHED')",
                owner.tenantId(), code, code, kind);
    }

    private static void version(Actor owner, String code, int version, String status, String digest) {
        db.update("""
                insert into skill.skill_version(tenant_id,skill_code,version_no,status,contract,sha256,semantic_digest)
                values (?,?,?,?,'{"type":"HTTP"}'::jsonb,?,?)
                """, owner.tenantId(), code, version, status, digest, digest);
    }

    @Test
    @Order(1)
    void disabledByDefaultAndOnlyOneAuthorizedPilotIsEnrolled() {
        assertTrue(catalog.forApplication(ADMIN, APP).entries().isEmpty());
        assertNull(catalog.list(ADMIN).pilot());
        var enrollment = new BuiltinSkillCatalog.Enroll("pilot-once", APP, "启用单 App 验证");
        assertEquals(403, assertThrows(PlatformException.class, () -> catalog.enroll(EDITOR, enrollment)).status());
        var pilot = catalog.enroll(ADMIN, enrollment);
        assertEquals(APP, pilot.appCode());
        assertEquals("pilot-admin", pilot.createdBy());
        assertEquals(pilot, catalog.enroll(ADMIN, enrollment));
        assertThrows(PlatformException.class,
                () -> catalog.enroll(OTHER_ADMIN, new BuiltinSkillCatalog.Enroll("other-scope", APP, "不同租户")));
        assertThrows(PlatformException.class,
                () -> catalog.enroll(ADMIN, new BuiltinSkillCatalog.Enroll("other-app", "other-app", "不同应用")));
        assertNull(catalog.list(OTHER_ADMIN).pilot());
        assertTrue(catalog.forApplication(ADMIN, "other-app").entries().isEmpty());
        assertTrue(catalog.forApplication(OTHER_ADMIN, APP).entries().isEmpty());
        assertEquals(1, auditCount());
    }

    @Test
    @Order(2)
    void freezesOnlyExactPublishedToolInSameTenant() {
        for (var rejected : new BuiltinSkillCatalog.VersionChange[] {
            version("wrong-tenant-digest", 0, 1, DIGEST_OTHER),
            version("draft-version", 0, 3, DIGEST_DRAFT),
            version("archived-version", 0, 4, DIGEST_ARCHIVED),
        }) {
            assertThrows(PlatformException.class, () -> catalog.replace(ADMIN, SKILL, rejected));
        }
        assertThrows(PlatformException.class,
                () -> catalog.replace(ADMIN, "guide_trial", version("guide-version", 0, 1, DIGEST_GUIDE)));
        assertTrue(catalog.forApplication(ADMIN, APP).entries().isEmpty());
        assertEquals(1, auditCount());
        var change = version("pin-first", 0, 1, DIGEST_ONE);
        var entry = catalog.replace(ADMIN, SKILL, change);
        assertEquals(1, entry.skillVersion());
        assertEquals(DIGEST_ONE, entry.skillSha256());
        assertTrue(entry.skillVersionId() > 0);
        assertTrue(entry.enabled());
        assertEquals(1, entry.revision());
        assertEquals(entry, catalog.replace(ADMIN, SKILL, change));
        assertThrows(PlatformException.class,
                () -> catalog.replace(ADMIN, SKILL, version("pin-first", 1, 2, DIGEST_TWO)));
        assertEquals(2, auditCount());
    }

    @Test
    @Order(3)
    void replacesExactVersionWithoutClearingEmergencyAndKeepsAudit() {
        var frozen = catalog.forApplication(ADMIN, APP).entries().getFirst();
        var disable = new BuiltinSkillCatalog.Emergency("stop-now", 1L, "disable", "紧急暂停校验");
        assertEquals(403, assertThrows(PlatformException.class, () -> catalog.emergency(EDITOR, SKILL, disable)).status());
        var stopped = catalog.emergency(ADMIN, SKILL, disable);
        assertFalse(stopped.enabled());
        assertEquals("紧急暂停校验", stopped.reason());
        // Match the status transition of SkillCatalog.publish so the old published pin is historical.
        db.update("update skill.skill_version set status='ARCHIVED' where tenant_id=? and skill_code=? and version_no=1",
                ADMIN.tenantId(), SKILL);
        db.update("update skill.skill_version set status='PUBLISHED' where tenant_id=? and skill_code=? and version_no=2",
                ADMIN.tenantId(), SKILL);
        var newVersion = catalog.replace(ADMIN, SKILL, version("upgrade-while-stopped", 2, 2, DIGEST_TWO));
        assertFalse(newVersion.enabled());
        assertEquals(2, newVersion.skillVersion());
        assertEquals(3, newVersion.revision());
        assertEquals("紧急暂停校验", newVersion.emergencyReason());
        assertEquals("pilot-admin", newVersion.emergencyBy());
        assertEquals(stopped, catalog.emergency(ADMIN, SKILL, disable));
        assertTrue(frozen.enabled());
        assertEquals(DIGEST_ONE, frozen.skillSha256());
        var resumed = catalog.emergency(ADMIN, SKILL,
                new BuiltinSkillCatalog.Emergency("resume", 3L, "enable", "已核对，恢复服务"));
        assertTrue(resumed.enabled());
        assertEquals(2, resumed.skillVersion());
        assertEquals(DIGEST_TWO, resumed.skillSha256());
        assertEquals(4, resumed.revision());
        assertEquals("pilot-admin", resumed.updatedBy());
        assertEquals(1, db.queryForObject("""
                select count(*) from skill.platform_builtin_skill_audit
                where request_id='stop-now' and actor_id='pilot-admin'
                  and before_state->>'enabled'='true' and after_state->>'enabled'='false'
                """, Integer.class));
    }

    @Test
    @Order(4)
    void expectedRevisionSerializesConcurrentWriters() throws Exception {
        var workflows = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> first = () -> attempt("race-one");
            Callable<Integer> second = () -> attempt("race-two");
            var outcomes = workflows.invokeAll(java.util.List.of(first, second), 10, TimeUnit.SECONDS);
            assertEquals(java.util.List.of(200, 409),
                    java.util.stream.Stream.of(outcomes.get(0).get(), outcomes.get(1).get()).sorted().toList());
            assertEquals(5, catalog.forApplication(ADMIN, APP).entries().getFirst().revision());
            assertEquals(6, auditCount());
        } finally {
            workflows.shutdownNow();
        }
    }

    private static int attempt(String request) {
        try {
            catalog.replace(ADMIN, SKILL, version(request, 4, 2, DIGEST_TWO));
            return 200;
        } catch (PlatformException conflict) {
            return conflict.status();
        }
    }

    private static BuiltinSkillCatalog.VersionChange version(String request, long revision, int version, String digest) {
        return new BuiltinSkillCatalog.VersionChange(request, revision, version, digest, 10, "核对精确版本");
    }

    private static int auditCount() {
        return db.queryForObject("select count(*) from skill.platform_builtin_skill_audit", Integer.class);
    }

    private static String latestMigration() {
        return db.queryForObject("""
                select version from skill.flyway_schema_history where success and version is not null
                order by installed_rank desc limit 1
                """, String.class);
    }
}
