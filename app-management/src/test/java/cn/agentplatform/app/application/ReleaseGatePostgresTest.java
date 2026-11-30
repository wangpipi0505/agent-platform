package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Digest;
import cn.agentplatform.common.PlatformException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "R55_ISOLATED_DB", matches = "true")
class ReleaseGatePostgresTest {
    @TempDir Path evidence;

    @Test
    void dataDecisionControlsPublicationAndAuditsTamperingAndRevocation() throws Exception {
        var ds = new DriverManagerDataSource(TestDatabase.url(), TestDatabase.user(), TestDatabase.password());
        var flyway = Flyway.configure().dataSource(ds).schemas("app").defaultSchema("app")
                .locations("classpath:db/migration").outOfOrder(true).load();
        flyway.migrate();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        var db = new JdbcTemplate(ds);
        var manager = new DataSourceTransactionManager(ds);
        var tx = new TransactionTemplate(manager);
        var file = evidence.resolve("manifest.sha256");
        Files.writeString(file, "test-evidence A");
        String digest = Digest.sha256("test-evidence A");
        String tenant = UUID.randomUUID().toString();
        var administrator = new Actor(tenant, "administrator", Set.of("ADMIN"), Map.of());
        var operator = new Actor(tenant, "release-operator", Set.of("OPERATOR"), Map.of());
        String scopeId = "sample-app";
        var scope = new ReleaseGate.Scope("APP", scopeId);
        var platform = new ReleaseGate.Scope("PLATFORM", "platform");
        var gate = new ReleaseGate(db, new PlatformAccessService(db), manager, "DATA", file.toString(), "test-v1");
        db.update("insert into app.platform_user_role (tenant_id,subject,platform_role,granted_by) values (?,?,?,?)",
                tenant, administrator.principalId(), "ADMIN", "test");
        db.update("insert into app.platform_user_role (tenant_id,subject,platform_role,granted_by) values (?,?,?,?)",
                tenant, operator.principalId(), "OPERATOR", "test");
        assertThat(gate.inspect(administrator, scope).reason()).isEqualTo("NO_RECORD");
        assertRejected(() -> tx.executeWithoutResult(s -> gate.requirePublication(administrator, scopeId)), 409, "NO_RECORD");
        Instant expires = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        assertRejected(() -> gate.decide(operator, scope, "ACCEPTED", digest, expires), 403, "PLATFORM_CAPABILITY_DENIED");
        db.update("insert into app.role_capability (role,capability,updated_by) values ('OPERATOR','release.authorize','test')");
        var decision = gate.decide(operator, scope, "ACCEPTED", digest, expires);
        assertThat(gate.decide(operator, scope, "ACCEPTED", digest, expires.plusSeconds(1)).id()).isEqualTo(decision.id());
        assertThat(gate.inspect(operator, scope)).satisfies(state -> {
            assertThat(state.state()).isEqualTo("RELEASABLE");
            assertThat(state.decidedBy()).isEqualTo("release-operator");
            assertThat(state.digestPrefix()).isEqualTo(digest.substring(0, 12));
            assertThat(state.validUntil()).isEqualTo(expires);
        });
        assertThat(gate.inspect(operator, platform).reason()).isEqualTo("NO_RECORD");
        tx.executeWithoutResult(s -> gate.requirePublication(administrator, scopeId));
        Files.writeString(file, "test-evidence B");
        assertRejected(() -> tx.executeWithoutResult(s -> gate.requirePublication(administrator, scopeId)), 409, "DIGEST_MISMATCH");
        assertThat(db.queryForList("select reason from app.release_authorization_audit where tenant_id=? order by id",
                String.class, tenant)).containsExactly("ACCEPTED", "DIGEST_MISMATCH");
        db.update("update app.release_authorization set decided_at=now()-interval '2 hours',valid_until=now()-interval '1 hour' where id=?",
                decision.id());
        assertThat(gate.inspect(operator, scope).reason()).isEqualTo("EXPIRED");
        gate.decide(operator, scope, "REVOKED", digest, null);
        assertRejected(() -> tx.executeWithoutResult(s -> gate.requirePublication(administrator, scopeId)), 409, "REVOKED");
        assertRejected(() -> gate.decide(operator, scope, "ACCEPTED", digest, expires), 409, "RELEASE_DECISION_CONFLICT");
        assertThat(db.queryForObject("select count(*) from app.release_authorization where tenant_id=? and status='ACTIVE'",
                Integer.class, tenant)).isEqualTo(1);
    }

    @Test
    void ungrantedBuilderCannotWriteAReleaseDecision() throws Exception {
        var db = isolatedDatabase();
        var gate = isolatedGate(db);
        var builder = grant(db, "BUILDER");
        assertRejected(() -> gate.decide(builder, new ReleaseGate.Scope("APP", "qualified-app"),
                "ACCEPTED", Digest.sha256("local evidence"), Instant.now().plusSeconds(120)), 403,
                "PLATFORM_CAPABILITY_DENIED");
        assertThat(db.queryForObject("select count(*) from app.release_authorization where tenant_id=?",
                Integer.class, builder.tenantId())).isZero();
    }

    @Test
    void theNextPublicationIsBlockedImmediatelyAfterRevocation() throws Exception {
        var db = isolatedDatabase();
        var gate = isolatedGate(db);
        var approver = grant(db, "ADMIN");
        var scope = new ReleaseGate.Scope("APP", "qualified-app");
        var digest = Digest.sha256("local evidence");
        gate.decide(approver, scope, "ACCEPTED", digest, Instant.now().plusSeconds(120));
        gate.requirePublication(approver, scope.id());
        gate.decide(approver, scope, "REVOKED", digest, null);
        assertRejected(() -> gate.requirePublication(approver, scope.id()), 409, "REVOKED");
        assertThat(gate.inspect(approver, scope).reason()).isEqualTo("REVOKED");
    }

    private JdbcTemplate isolatedDatabase() {
        var ds = new DriverManagerDataSource(TestDatabase.url(), TestDatabase.user(), TestDatabase.password());
        Flyway.configure().dataSource(ds).schemas("app").defaultSchema("app")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        return new JdbcTemplate(ds);
    }

    private ReleaseGate isolatedGate(JdbcTemplate db) throws Exception {
        var manifest = evidence.resolve("manifest.sha256");
        Files.writeString(manifest, "local evidence");
        return new ReleaseGate(db, new PlatformAccessService(db), new DataSourceTransactionManager(db.getDataSource()),
                "DATA", manifest.toString(), "test-v1");
    }

    private static Actor grant(JdbcTemplate db, String role) {
        var actor = new Actor(UUID.randomUUID().toString(), "actor", Set.of(role), Map.of());
        db.update("insert into app.platform_user_role(tenant_id,subject,platform_role,granted_by) values (?,?,?,'test')",
                actor.tenantId(), actor.principalId(), role);
        return actor;
    }

    private static void assertRejected(Runnable operation, int status, String detail) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(PlatformException.class, error -> {
            assertThat(error.status()).isEqualTo(status);
            assertThat(Set.of(error.code(), error.getMessage())).contains(detail);
        });
    }
}
