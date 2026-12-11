package cn.agentplatform.app.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.authority.ConsoleReadRoutes;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named="R56_ISOLATED_DB", matches="true")
class VersionImpactAccessPostgresTest {
    @Test
    void requiresBuildAuthorityForTheRequestedApplication() {
        var source = new DriverManagerDataSource(TestDatabase.url(),TestDatabase.user(),TestDatabase.password());
        Flyway.configure().dataSource(source).schemas("app").defaultSchema("app")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        var db = new JdbcTemplate(source);
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            String tenant = "impact-" + UUID.randomUUID();
            db.update("""
                    insert into app.platform_user_role(tenant_id,subject,platform_role,app_scope,granted_by)
                    values (?,'builder','BUILDER','["visible-app"]','fixture'), (?,'viewer','USER','[]','fixture')
                    """,tenant,tenant);
            var access = new PlatformAccessService(db);
            var builder = new Actor(tenant,"builder",Set.of(),Map.of());
            var route = ConsoleReadRoutes.match("GET", "/admin/apps/visible-app/version-impact");
            access.requireConsoleRead(builder,route,"visible-app");
            assertThatThrownBy(() -> access.requireConsoleRead(builder,route,"private-app")).hasMessageContaining("平台授权");
            assertThatThrownBy(() -> access.requireConsoleRead(builder,route,null)).hasMessageContaining("平台授权");
            assertThatThrownBy(() -> access.requireConsoleRead(new Actor("other","builder",Set.of("ADMIN"),Map.of()),
                    route,"visible-app")).hasMessageContaining("平台授权");
            assertThatThrownBy(() -> access.requireConsoleRead(new Actor(tenant,"viewer",Set.of("EDITOR"),Map.of()),
                    route,"visible-app")).hasMessageContaining("平台授权");
        });
    }
}
