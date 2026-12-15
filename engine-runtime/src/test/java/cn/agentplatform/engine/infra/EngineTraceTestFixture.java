package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Actor;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Each test class opens its own data source, transaction manager, and trace store. */
record EngineTraceTestFixture(JdbcTemplate db, TraceStore store) {
    static EngineTraceTestFixture migrated() {
        var source = new DriverManagerDataSource(
                EngineTestDatabase.url(), EngineTestDatabase.user(), EngineTestDatabase.password());
        var db = new JdbcTemplate(source);
        var store = new TraceStore(db, new DataSourceTransactionManager(source));
        Flyway.configure()
                .dataSource(source)
                .schemas("engine")
                .defaultSchema("engine")
                .locations("classpath:db/migration")
                .load()
                .migrate();
        return new EngineTraceTestFixture(db, store);
    }

    static Actor editor() {
        return new Actor("engine-test", "alice", Set.of("EDITOR"), Map.of());
    }

    static String insertEmptySession(JdbcTemplate db, Actor actor, String prefix, String appCode) {
        String sessionId = prefix + UUID.randomUUID();
        db.update("""
                insert into engine.chat_session(public_id, tenant_id, principal_id, app_code, snapshot)
                values (?, ?, ?, ?, '{}')
                """, sessionId, actor.tenantId(), actor.principalId(), appCode);
        return sessionId;
    }
}
