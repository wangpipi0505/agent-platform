package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.authority.AuthorityContext;
import cn.agentplatform.common.authority.PortalRuntimeRoutes;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "R55_ISOLATED_DB", matches = "true")
class PortalChatRunReadsPostgresTest {
    @Test
    void failureDetailLifecycleAndReceiptsStayInsideTheOwnedApplication() {
        var ds = new DriverManagerDataSource(System.getenv("AGENT_DB_URL"), System.getenv("AGENT_DB_USER"),
                System.getenv("AGENT_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).schemas("engine").defaultSchema("engine")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        var db = new JdbcTemplate(ds);
        String run = id("r_");
        String session = id("s_");
        String tenant = UUID.randomUUID().toString();
        String app = "test-app";
        var owner = new Actor(tenant, "alice", Set.of("USER"), Map.of());
        var peer = new Actor(tenant, "bob", Set.of("USER"), Map.of());
        db.update("""
                insert into engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot)
                    values (?,?,?,?,'{}')
                """, session, tenant, owner.principalId(), app);
        db.update("""
                insert into engine.chat_turn(session_id,turn_no,request_id,inputs,run_public_id)
                    values (?,1,'first','{}',?)
                """, session, run);
        long rid = db.queryForObject("""
                insert into engine.run(public_id,app_code,app_version_id,trigger_type,status,stop_reason,
                    principal_id,tenant_id,input_ref,version_refs,guard_ctx,budget,snapshot,inputs,error,event_seq)
                values (?,?,1,'CHAT','FAILED','SYS-MODEL-503',?,?,'input','{}','{}','{}','{}','{}',
                    '{"semantic":"SYS-MODEL-503","message":"sensitive raw exception"}',2)
                returning id
                """, Long.class, run, app, owner.principalId(), tenant);
        String digest = "0".repeat(64);
        db.update("""
                insert into engine.run_authority(run_id,tenant_id,principal_id,grant_ref,grant_expires_at,
                    initial_ceiling,resource_digest,source_kind,origin_authentication_id,app_version_id,app_version_no,
                    root_kind,root_id,initial_ceiling_sha256,accepted_snapshot_sha256,admission_decision_id,
                    authorization_version,operation_id)
                values (?,?,?,'grant',now()+interval '1 hour','{}',?,'PORTAL','portal',1,1,'portal-chat-session',?,
                    ?,?,'admit','original','operation')
                """, rid, tenant, owner.principalId(), digest, app + "@" + session, digest, digest);
        db.update("""
                insert into engine.run_event(run_id,seq,type,payload)
                values (?,1,'RUN_STARTED','{"raw":"private"}'),(?,2,'RUN_FINISHED','{"status":"FAILED","raw":"secret"}')
                """, rid, rid);
        var store = new TraceStore(db, new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        var scopes = mock(PortalRuntimeAccess.class);
        when(scopes.current()).thenReturn(new PortalRuntimeAccess.Grant(Map.of("USER", PortalRuntimeAccess.Scope.ALL)));
        var reads = new PortalChatRunReads(store, scopes);
        try (var context = mockStatic(AuthorityContext.class)) {
            var detail = reads.status(run, app, owner);
            context.verify(() -> AuthorityContext.requireFor(owner, PortalRuntimeRoutes.runReadResource(app, run)));
            assertThat(detail).containsEntry("reason", "SYS-MODEL-503");
            assertThat(detail.toString()).doesNotContain("sensitive", "snapshot", "inputs");
            assertThat(reads.events(run, app, owner, 1)).containsExactly(
                    new PortalChatRunReads.Event(2, "RUN_FINISHED", Map.of("status", "FAILED")));
            assertThat(reads.semanticResults(run, app, owner)).isEmpty();
            for (var operation : java.util.List.<Runnable>of(
                    () -> reads.status(run, app, peer), () -> reads.events(run, "another-app", owner, 0),
                    () -> reads.semanticResults(run, app, peer))) {
                assertThatThrownBy(operation::run).isInstanceOfSatisfying(PlatformException.class,
                        error -> assertThat(error.status()).isEqualTo(403));
            }
            db.update("update engine.run_authority set blocked_reason='AUTHORITY_DENIED' where run_id=?", rid);
            assertThatThrownBy(() -> reads.status(run, app, owner)).isInstanceOfSatisfying(PlatformException.class,
                    error -> assertThat(error.status()).isEqualTo(403));
        }
    }

    private static String id(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }
}
