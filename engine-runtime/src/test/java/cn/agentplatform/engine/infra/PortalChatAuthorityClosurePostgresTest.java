package cn.agentplatform.engine.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;

@EnabledIfEnvironmentVariable(named = "ENGINE_PG_TEST", matches = "true")
class PortalChatAuthorityClosurePostgresTest {
    static JdbcTemplate db;
    static RunOrphanConvergence recovery;

    @BeforeAll
    static void connect() {
        TracePostgresTest.connect(EngineTestDatabase.isolatedUrl("agent_platform_portal_closure_test"));
        db = TracePostgresTest.db;
        recovery = new RunOrphanConvergence(TracePostgresTest.store);
    }

    @Test
    void closesDeniedAndExpiredTurnsExactlyOnceAfterLeasesEnd() {
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource());
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(tx -> {
            assertClosures();
            tx.setRollbackOnly();
        });
    }

    private void assertClosures() {
        String denied = session("AUTHORITY_DENIED", false);
        String expired = session(null, true);
        String retry = session("AUTHORITY_UNAVAILABLE", false);
        String current = session(null, false);
        String busy = session("AUTHORITY_DENIED", false);
        db.update("update engine.run set dispatch_owner='test-worker', dispatch_until=now()+interval '1 minute' where public_id=?", busy);
        recovery.converge();
        recovery.converge();
        for (String sid : new String[]{denied, expired}) {
            assertThat(db.queryForList("""
                    select data->>'reason' from engine.session_event where session_id=? and type='turn/end'
                    """, String.class, sid)).containsExactly("interrupted");
            assertThat(db.queryForObject("select status from engine.chat_turn_state where session_id=?", String.class, sid))
                    .isEqualTo("FAILED");
            assertThat(db.queryForObject("select count(*) from engine.model_invocation m join engine.run r on r.id=m.run_id where r.public_id=?",
                    Integer.class, sid)).isZero();
        }
        for (String sid : new String[]{retry, current, busy}) {
            assertThat(db.queryForObject("select count(*) from engine.session_event where session_id=?", Integer.class, sid)).isZero();
        }
    }

    private String session(String blocked, boolean expired) {
        String sid = "s_" + UUID.randomUUID().toString().replace("-", "");
        db.update("insert into engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot) values(?,'test','alice','chat','{}')", sid);
        long run = db.queryForObject("""
                insert into engine.run(public_id,app_code,app_version_id,trigger_type,status,principal_id,tenant_id,
                    input_ref,version_refs,guard_ctx,budget,snapshot,inputs,mode)
                values (?,'chat',1,'CHAT','RUNNING','alice','test','pg:test','{}','{}','{}','{}','{}','AUTO') returning id
                """, Long.class, sid);
        db.update("insert into engine.chat_turn(session_id,turn_no,request_id,inputs,run_public_id) values(?,1,'one','{}',?)", sid, sid);
        db.update("""
                insert into engine.run_authority(run_id,tenant_id,principal_id,grant_ref,grant_expires_at,initial_ceiling,
                  resource_digest,source_kind,origin_authentication_id,app_version_id,app_version_no,root_kind,root_id,
                  initial_ceiling_sha256,accepted_snapshot_sha256,admission_decision_id,authorization_version,operation_id,
                  blocked_reason,retry_not_before)
                values (?,'test','alice',?,now() + (? * interval '1 hour'),'{}',repeat('a',64),'PORTAL','origin',1,1,
                  'portal-chat-session',?,repeat('b',64),repeat('c',64),'decision','v1','operation',?,
                  case when ? then now()+interval '10 seconds' end)
                """, run, sid, expired ? -1 : 1, "chat@" + sid, blocked, "AUTHORITY_UNAVAILABLE".equals(blocked));
        return sid;
    }
}
