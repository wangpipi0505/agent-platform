package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Json;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="ENGINE_PG_TEST",matches="true")
class PreviousQueryPostgresTest {
    static JdbcTemplate db;
    static TransactionTemplate tx;
    static TraceStore store;
    static final String DIGEST="a".repeat(64), OWNER="proof-fixture";
    final String session="s_"+key(), first="r_"+key(), next="r_"+key();
    static String key(){return UUID.randomUUID().toString().replace("-","");}
    @BeforeAll static void connect() {
        var url=EngineTestDatabase.isolatedUrl("agent_platform_replay_read_test");
        var ds=new DriverManagerDataSource(url,EngineTestDatabase.user(),EngineTestDatabase.password());
        org.flywaydb.core.Flyway.configure().dataSource(ds).schemas("engine").defaultSchema("engine")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        db=new JdbcTemplate(ds);
        var manager=new DataSourceTransactionManager(ds);
        tx=new TransactionTemplate(manager);
        store=new TraceStore(db,manager);
    }
    long run(int turn,String publicId,String message) {
        var snapshot=Json.write(Map.of("chatSession",Map.of("sessionId",session,"turnNo",turn),"config",Map.of("tools",List.of(
                Map.of("code","lookup","skillVersionId",42,"contractDigest",DIGEST,"execution",Map.of("readonly",true,"sideEffect",false))))));
        String input=Json.write(Map.of("message",message));
        db.update("insert into engine.chat_turn(session_id,turn_no,request_id,run_public_id,inputs) values(?,?,?, ?,?::jsonb)",session,turn,"q"+turn,publicId,input);
        return db.queryForObject("""
            insert into engine.run(public_id,app_code,app_version_id,trigger_type,status,principal_id,tenant_id,
                 input_ref,version_refs,guard_ctx,budget,snapshot,inputs)
            values(?,'chat',1,'CHAT','SUCCEEDED',?,?,'fixture','{}','{"roles":["USER"],"attributes":{}}','{}',?::jsonb,?::jsonb)
            returning id""",Long.class,publicId,OWNER,OWNER,snapshot,input);
    }
    long call(long run) {
        long node=db.queryForObject("insert into engine.node_instance(run_id,step_seq,node_type,status,definition) values(?,1,'LLM','SUCCEEDED','{}') returning id",Long.class,run);
        long attempt=db.queryForObject("insert into engine.attempt(node_instance_id,attempt_no,status,idempotency_key,request_snapshot_ref,request_snapshot) values(?,1,'SUCCEEDED',?,'fixture','{}') returning id",Long.class,node,key());
        return db.queryForObject("""
            insert into engine.tool_call(run_id,node_instance_id,call_seq,skill_version_id,args_digest,idempotency_key,status,
              skill_code,args,attempt_id,skill_contract_sha256,result)
            values(?,?,1,42,?,?,'SUCCEEDED','lookup','{}',?,?,'{"structured":{"count":3},"error":null,"isMock":false}') returning id
            """,Long.class,run,node,DIGEST,key(),attempt,DIGEST);
    }
    void event(int seq,long call,boolean synthetic) {
        db.update("insert into engine.session_event(session_id,seq,type,occurred_at,data) values(?,?,'tool/result',?::timestamptz,?::jsonb)",
                session,seq,PreviousQueryTest.AT,Json.write(Map.of("callId",""+call,"synthetic",synthetic,"meta",Map.of("status","SUCCEEDED"))));
    }
    @Test void requeryAdmissionBindsOriginalInputsAndContractsAndRejectsOtherScopes() {
        var config=Json.read("""
            {"type":"CHAT","appCode":"chat","versionNo":1,"config":{"skillRefs":[{"code":"lookup","version":1}]}}
            """);
        var fixtureSkill=Json.read("""
            {"skillVersionId":42,"code":"lookup","versionNo":1,"status":"PUBLISHED","guard":{"roles":["USER"]},
             "digest":"DIGEST","execution":{"readonly":true,"sideEffect":false},"definition":{},"inputSchema":{},"outputSchema":{}}
            """.replace("DIGEST",DIGEST));
        var client=new RuntimeClients(){
            @Override public com.fasterxml.jackson.databind.JsonNode get(String service,String path,cn.agentplatform.common.Actor actor){
                return service.equals("skill") ? fixtureSkill : config;
            }
        };
        var agent=new cn.agentplatform.engine.application.AgentDriver(store,client,new cn.agentplatform.engine.application.ContextAssembler());
        var service=org.mockito.Mockito.spy(SchedulerTestResources.runs(store,client,new cn.agentplatform.engine.application.FlowDriver(store,agent),agent));
        var sessions=new cn.agentplatform.engine.application.ChatSessions(store,client,service);
        var actor=new cn.agentplatform.common.Actor(OWNER,OWNER,java.util.Set.of("USER"),Map.of());
        String accepted="r_"+key();
        try {
            tx.executeWithoutResult(status->{
                status.setRollbackOnly();
                db.update("insert into engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot,next_turn) values(?,?,?,'chat',?::jsonb,2)",
                          session,OWNER,OWNER,Json.write(config));
                long a=run(1,first,"查场景"); event(1,call(a),false);
                db.update("update engine.chat_session set event_watermark=1 where public_id=?",session);
                var view=service.clientStatus(first,actor);
                assertEquals(Map.of("sessionId",session,"runId",first),view.get("readOnlyReplay"));
                var receipt=(Map<?,?>)((List<?>)view.get("toolReceipts")).getFirst();
                assertEquals(false,receipt.get("isMock"));
                assertEquals(PreviousQueryTest.AT,((java.sql.Timestamp)receipt.get("observedAt")).toInstant().toString());
                var body=Json.tree(Map.of("requestId","fresh","inputs",Map.of("message","changed by caller"),"readOnlyReplayOf",first));
                var other=new cn.agentplatform.common.Actor(OWNER,OWNER,java.util.Set.of("VIEWER"),Map.of());
                assertThrows(cn.agentplatform.common.PlatformException.class,()->sessions.turn("chat",session,body,other));
                ((com.fasterxml.jackson.databind.node.ObjectNode)fixtureSkill).put("digest","b".repeat(64));
                assertThrows(cn.agentplatform.common.PlatformException.class,()->sessions.turn("chat",session,body,actor));
                ((com.fasterxml.jackson.databind.node.ObjectNode)fixtureSkill).put("digest",DIGEST);
                var wrong=body.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode)wrong).put("readOnlyReplayOf","r_"+key());
                assertThrows(cn.agentplatform.common.PlatformException.class,()->sessions.turn("chat",session,wrong,actor));
                assertEquals(1,db.queryForObject("select count(*) from engine.chat_turn where session_id=?",Integer.class,session));
                org.mockito.Mockito.doReturn(null).when(service).reserveSessionTurn();
                org.mockito.Mockito.doAnswer(invocation->{
                    com.fasterxml.jackson.databind.JsonNode req=invocation.getArgument(1),source=invocation.getArgument(2);
                    assertEquals("查场景",req.at("/inputs/message").asText());
                    assertEquals(DIGEST,source.at("/chatSession/readOnlyReplay/contractDigest").asText());
                    assertEquals(42,source.at("/chatSession/readOnlyReplay/skillVersionId").asLong());
                    return Map.of("runId",accepted);
                }).when(service).createReservedSessionTurn(org.mockito.ArgumentMatchers.eq("chat"),org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.eq(actor),org.mockito.ArgumentMatchers.isNull());
                assertEquals(accepted,sessions.turn("chat",session,body,actor).get("runId"));
                assertEquals(first,db.queryForObject("select read_only_replay_of from engine.chat_turn where session_id=? and turn_no=2",String.class,session));
                var downgraded=Json.tree(Map.of("requestId","fresh","inputs",Map.of("message","查场景")));
                assertThrows(cn.agentplatform.common.PlatformException.class,()->sessions.turn("chat",session,downgraded,actor));
            });
        } finally {SchedulerTestResources.close();}
    }

    @Test void restatementConstrainsModelAndIgnoresAnUnrequestedToolCall() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            db.update("insert into engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot) values(?,?,?,'chat','{}')",session,OWNER,OWNER);
            long a=run(1,first,"查询场景总数"),b=run(2,next,PreviousQueryTest.ASK);
            db.update("update engine.run set output='{\"text\":\"共有 3 项\"}' where id=?",a);
            event(1,call(a),false);
            db.update("update engine.chat_session set event_watermark=1 where public_id=?",session);
            var entry=Json.read("{\"modelEntryId\":1}");
            var ref=Map.of("modelEntryId",1,"entry",entry,"modelBindingRef",Map.of("bindingId",1,
                    "sha256",cn.agentplatform.common.Digest.sha256(Json.canonical(entry))));
            db.update("update engine.run set status='RUNNING',snapshot=jsonb_set(snapshot,'{dependencyVersions}',?::jsonb) where id=?",
                    Json.write(Map.of("modelRefs",List.of(ref))),b);
            var current=db.queryForMap("select * from engine.run where id=?",b);
            assertNotNull(PreviousQuery.forExecution(db,current));
            db.update("update engine.run set snapshot=jsonb_set(snapshot,'{config,tools}','[]') where id=?",b);
            assertNull(PreviousQuery.forExecution(db,current));
            db.update("update engine.run set snapshot=?::jsonb where id=?",current.get("snapshot").toString(),b);
            long node=db.queryForObject("insert into engine.node_instance(run_id,step_seq,node_type,status,definition) values(?,1,'AGENT','READY','{}') returning id",Long.class,b);
            var claim=store.claim(node,"fixture-worker");
            var sent=new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
            var client=new RuntimeClients(){
                @Override public com.fasterxml.jackson.databind.JsonNode post(String service,String path,Object body,cn.agentplatform.common.Actor actor){
                    if (path.equals("/internal/model/measure")) return Json.read("{\"inputTokens\":40,\"contextWindow\":10000,\"maxOutputTokens\":2048,\"tokenizer\":\"fixture\",\"exact\":false}");
                    throw new AssertionError("unexpected outbound "+path);
                }
                @Override public com.fasterxml.jackson.databind.JsonNode chatStream(Object body,cn.agentplatform.common.Actor actor,java.util.function.Consumer<String> chunk){
                    sent.add(Json.tree(body)); chunk.accept("本轮刚刚查询");
                    return Json.read("{\"text\":\"\",\"toolCalls\":[{\"id\":\"request\",\"name\":\"lookup\",\"arguments\":{}}],\"usage\":{},\"actualModel\":\"fixture\"}");
                }
            };
            var actor=new cn.agentplatform.common.Actor(OWNER,OWNER,java.util.Set.of("USER"),Map.of());
            var config=(com.fasterxml.jackson.databind.node.ObjectNode)TraceStore.json(current.get("snapshot")).path("config").deepCopy();
            config.put("modelEntryId",1);
            var driver=new cn.agentplatform.engine.application.AgentDriver(store,client,new cn.agentplatform.engine.application.ContextAssembler());
            var output=driver.drive(current,claim,config,TraceStore.json(current.get("inputs")),actor,false);
            assertEquals(1,sent.size());
            assertTrue(sent.getFirst().path("toolDefinitions").isArray() && sent.getFirst().path("toolDefinitions").isEmpty());
            assertTrue(sent.getFirst().path("messages").toString().contains(PreviousQueryTest.AT));
            assertTrue(sent.getFirst().path("messages").toString().contains("本轮未重新查询"));
            assertTrue(output.path("text").asText().contains("3"));
            var replayed=driver.drive(current,claim,config,TraceStore.json(current.get("inputs")),actor,false);
            assertEquals(output,replayed);
            assertEquals(1,sent.size(),"the same durable round must reuse its model reply");
            assertEquals(1,db.queryForObject("select count(*) from engine.model_invocation where run_id=?",Integer.class,b));
            assertEquals(0,db.queryForObject("select count(*) from engine.tool_call where run_id=?",Integer.class,b));
            assertEquals(0,db.queryForObject("select count(*) from engine.session_event where session_id=? and seq>1 and type in ('tool/call','tool/result')",Integer.class,session));
        });
    }

    @Test void correctsHistoricalFixedAccountCountsOnlyForOwnedOrdinarySessions() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            db.update("insert into engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot) values(?,?,?,'chat','{}')",session,OWNER,OWNER);
            long a=run(1,first,"查询我的待办"),b=run(2,next,"请复述刚才的待办总数，并注明来源。"),c=call(a);
            var config=Json.tree(Map.of("code",FixedAccountCounts.CODE,"skillVersionId",42,"contractDigest",DIGEST,
                "execution",Map.of("readonly",true,"sideEffect",false),"contract",Map.of("httpMethod","GET","authScheme","BEARER",
                "authRef","vault:fixture","endpoint","http://localhost:18080/admin/confirmation-center/counts")));
            db.update("update engine.run set snapshot=jsonb_set(snapshot,'{config,tools,0}',?::jsonb), output=jsonb_build_object('text','你有0条待办') where id in (?,?)",Json.write(config),a,b);
            db.update("update engine.tool_call set skill_code=?, result=jsonb_set(result,'{structured}',?::jsonb) where id=?",FixedAccountCounts.CODE,
                      Json.write(Map.of("code","OK","data",Map.of("publishReview",0,"highRisk",0,"planConfirmation",0,"draftMemory",0,"total",0))),c);
            event(1,c,false);
            var old=Json.tree(Map.of("runId",first,"content","你有0条待办"));
            var safe=FixedAccountCounts.message(db,session,"chat",OWNER,OWNER,old);
            assertEquals(FixedAccountCounts.MODE,safe.path("confirmationAccountScope").asText());
            assertTrue(safe.path("content").asText().contains("接入账号可见的待办合计 0 项"));
            assertEquals(old,FixedAccountCounts.message(db,session,"chat",OWNER,"elsewhere",old));
            assertEquals(old,FixedAccountCounts.message(db,"s_"+key(),"chat",OWNER,OWNER,old));
            var previous=FixedAccountCounts.message(db,session,"chat",OWNER,OWNER,Json.tree(Map.of("runId",next,"content","你的待办为0")));
            assertTrue(previous.path("content").asText().startsWith("上轮接入账号"));
            db.update("update engine.run set status='RUNNING' where id=?",b);
            var current=db.queryForMap("select * from engine.run where id=?",b);
            var restated=PreviousQuery.forExecution(db,current);
            assertNotNull(restated);
            assertTrue(restated.fallback().startsWith("上轮接入账号"));
            assertFalse(restated.history().toString().contains("你有0条"));
            var history=cn.agentplatform.engine.application.ChatHistory.load(store,current).toString();
            assertFalse(history.contains("你有0条"));
            assertTrue(history.contains("接入账号可见"));
            db.update("update engine.tool_call set is_mock=true where id=?",c);
            assertNull(PreviousQuery.forExecution(db,current));
            assertFalse(FixedAccountCounts.message(db,session,"chat",OWNER,OWNER,old).path("content").asText().contains("合计"));
        });
    }

    @Test void usesOnlyOneCompletedReadOfThePriorTurnInTheSameScope() {
        tx.executeWithoutResult(status->{
            status.setRollbackOnly();
            db.update("insert into engine.chat_session(public_id,tenant_id,principal_id,app_code,snapshot) values(?,?,?,'chat','{}')",session,OWNER,OWNER);
            long a=run(1,first,"count"), b=run(2,next,PreviousQueryTest.ASK), c=call(a);
            var current=db.queryForMap("select * from engine.run where id=?",b);
            assertNull(PreviousQuery.observedAt(db,current));
            event(1,c,false);
            assertEquals(PreviousQueryTest.AT,PreviousQuery.singleReadReceipt(db,a));
            assertEquals(PreviousQueryTest.AT,PreviousQuery.observedAt(db,current));
            db.update("update engine.run set guard_ctx=jsonb_set(guard_ctx,'{roles}','[]') where id=?",b);
            assertNull(PreviousQuery.observedAt(db,current));
            db.update("update engine.run set guard_ctx=(select guard_ctx from engine.run where id=?) where id=?",a,b);
            db.update("update engine.tool_call set is_mock=true where id=?",c);
            assertNull(PreviousQuery.observedAt(db,current));
            db.update("update engine.tool_call set is_mock=false,skill_version_id=43 where id=?",c);
            assertNull(PreviousQuery.observedAt(db,current));
            db.update("update engine.tool_call set skill_version_id=42,skill_contract_sha256=? where id=?","b".repeat(64),c);
            assertNull(PreviousQuery.observedAt(db,current));
            db.update("update engine.tool_call set skill_contract_sha256=? where id=?",DIGEST,c);
            db.update("update engine.run set principal_id='unrelated' where id=?",a);
            assertNull(PreviousQuery.observedAt(db,current));
            db.update("update engine.run set principal_id=? where id=?",OWNER,a);
            db.update("update engine.tool_call set result='{}' where id=?",c);
            assertNull(PreviousQuery.observedAt(db,current));
            db.update("update engine.tool_call set result='{\"structured\":0}' where id=?",c);
            assertNull(PreviousQuery.singleReadReceipt(db,a));
            db.update("update engine.tool_call set result='{\"structured\":0,\"isMock\":false}' where id=?",c);
            db.update("""
                insert into engine.tool_call(run_id,node_instance_id,call_seq,skill_version_id,args_digest,idempotency_key,status,
                  skill_code,args,attempt_id,skill_contract_sha256,result)
                select run_id,node_instance_id,2,skill_version_id,args_digest,?,'FAILED',skill_code,args,attempt_id,skill_contract_sha256,null
                from engine.tool_call where id=?
                """,key(),c);
            assertNull(PreviousQuery.singleReadReceipt(db,a));
            db.update("delete from engine.tool_call where run_id=? and call_seq=2",a);
            call(b);
            assertNull(PreviousQuery.observedAt(db,current));
            assertEquals(PreviousQueryTest.AT,PreviousQuery.singleReadReceipt(db,a));
            event(2,c,true);
            assertNull(PreviousQuery.singleReadReceipt(db,a));
        });
    }
}
