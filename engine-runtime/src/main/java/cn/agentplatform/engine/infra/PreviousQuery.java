package cn.agentplatform.engine.infra;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/** Only server-owned evidence may identify a past query. An answer's prose cannot supply its time. */
public final class PreviousQuery {
    private PreviousQuery() {}

    private static final Pattern RESTATE = Pattern.compile(
            "(?:请)?(?:只|仅)?(?:复述|重述|概括|总结|改写|重复)(?:一下)?"
                    + "(?:上一轮|上轮|上一次|上次|刚才|刚刚)(?:的)?"
                    + "(?:[\\p{IsHan}A-Za-z0-9]{0,24})?(?:结果|答复|回答|数量|总数|数字|状态|清单|结论|统计)"
                    + "|(?:please )?(?:only )?(?:restate|rephrase|summarize|repeat) (?:the )?(?:previous|last) (?:query result|result|answer)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MIXED = Pattern.compile("不|未|别|勿|如果|是否|还是|不要|重新|刷新|最新|现在|当前|顺便|然后|接着|并|再|提交|批准|驳回|创建|删除|执行|处理|更新|撤销|核实|核对");

    static boolean restatement(String prompt) {
        String request = prompt.strip().replaceFirst("[。.!！]$","")
                .replaceFirst("[，,；;](?:请)?(?:不要|不用|无需)重新查询$","")
                .replaceFirst("[，,；;]?(?:并写明|并注明|和)(?:查询)?来源$","").strip();
        return !MIXED.matcher(request).find() && RESTATE.matcher(request).matches();
    }

    private static String timestamp(JsonNode value) {
        if (!value.isTextual()) return null;
        try { return Instant.parse(value.textValue()).toString(); }
        catch (DateTimeParseException invalid) { return null; }
    }

    // Called only with a proof-checked run-event material, never with model output or user fields.
    static String terminalReceipt(JsonNode event,long expectedRun) {
        if (event.path("run_id").asLong(-1) != expectedRun || !"RUN_FINISHED".equals(event.path("type").asText())
                || !"SUCCEEDED".equals(event.at("/payload/status").asText())) return null;
        return timestamp(event.at("/payload/serverReadQueryAt"));
    }

    // The caller validated the current run's frozen snapshot and inputs under its material scope.
    // The protected initial executor itself rejects runs with tool calls.
    static String fromAuthorizedHistory(JsonNode snapshot, JsonNode inputs) {
        if (!restatement(inputs.path("message").asText(""))) return null;
        var pointer = snapshot.path("chatSession");
        if (!pointer.path("sessionId").asText().matches("s_[a-f0-9]{32}") || !pointer.path("turnNo").isIntegralNumber()) return null;
        int previous = pointer.path("turnNo").asInt() - 1;
        var history = snapshot.at("/portalHistory/priorTurns");
        if (previous < 1 || !history.isArray() || history.isEmpty()) return null;
        var last = history.get(history.size()-1);
        if (last.path("turnNo").asInt(-1) != previous || !last.path("runId").asText().matches("r_[a-f0-9]{32}")
                || !last.path("inputScopeSha256").asText().matches("[a-f0-9]{64}")
                || !last.path("outputScopeSha256").asText().matches("[a-f0-9]{64}")) return null;
        return timestamp(last.path("serverReadQueryAt"));
    }

    /** Ordinary runs only. The source timestamp comes from the completed real tool receipt in that session. */
    public static String singleReadReceipt(JdbcTemplate db, long id) {
        var at = db.queryForObject("""
                select case when count(*)=1 and bool_and(not c.is_mock and c.status='SUCCEEDED' and
                    jsonb_typeof(c.result)='object' and coalesce(jsonb_typeof(c.result->'structured')<>'null',false)
                    and (c.result->'isMock'='false'::jsonb or (not jsonb_exists(c.result,'isMock') and receipt.explicit_real))
                    and c.result->>'error' is null
                    and c.skill_version_id>0 and trim(c.skill_contract_sha256) ~ '^[a-f0-9]{64}$'
                    and exists(select 1 from jsonb_array_elements(case when jsonb_typeof(r.snapshot->'config'->'tools')='array'
                        then r.snapshot->'config'->'tools' else '[]'::jsonb end) t
                      where t->>'code'=c.skill_code and t->>'skillVersionId'=c.skill_version_id::text
                        and t->>'contractDigest'=trim(c.skill_contract_sha256)
                        and t->'execution'->'readonly'='true'::jsonb and t->'execution'->'sideEffect'='false'::jsonb))
                    then max(receipt.at) end
                from engine.run r join engine.tool_call c on c.run_id=r.id
                left join lateral (
                    select case when count(*)=1 and bool_and(e.data->'meta'->>'status'='SUCCEEDED'
                        and coalesce(e.data->>'synthetic','false')='false' and coalesce(e.data->>'semantic','')<>'UNKNOWN'
                        and coalesce(e.data->'meta'->>'isMock','false')='false' and coalesce(e.data->>'isMock','false')='false')
                        then max(e.occurred_at) end as at, bool_and(e.data->'meta'->'isMock'='false'::jsonb) as explicit_real
                    from engine.session_event e where e.session_id=r.snapshot->'chatSession'->>'sessionId'
                      and e.type='tool/result' and e.data->>'callId'=c.id::text
                ) receipt on true
                where r.id=? and r.trigger_type='CHAT' and r.status='SUCCEEDED'
                  and not exists(select 1 from engine.run_authority a where a.run_id=r.id)
                """,Timestamp.class,id);
        return at == null ? null : at.toInstant().toString();
    }

    static Long priorRun(JdbcTemplate db, Map<String,Object> run, String expectedStatus) {
        if (!"CHAT".equals(run.get("trigger_type")) || !restatement(TraceStore.json(run.get("inputs")).path("message").asText(""))) return null;
        var prior = db.queryForList("""
                select p.id from engine.run r
                join engine.chat_session s on s.public_id=r.snapshot->'chatSession'->>'sessionId'
                   and (s.tenant_id,s.principal_id,s.app_code)=(r.tenant_id,r.principal_id,r.app_code)
                join engine.chat_turn current_turn on current_turn.session_id=s.public_id
                   and current_turn.turn_no::text=r.snapshot->'chatSession'->>'turnNo'
                   and (current_turn.run_public_id=r.public_id or (current_turn.run_public_id is null
                      and r.request_id='session:'||s.public_id||':'||current_turn.request_id))
                join engine.chat_turn t on t.session_id=s.public_id and t.turn_no=current_turn.turn_no-1
                join engine.run p on p.public_id=t.run_public_id and p.status='SUCCEEDED'
                   and p.snapshot->'chatSession'->>'sessionId'=s.public_id and p.snapshot->'chatSession'->>'turnNo'=t.turn_no::text
                   and (p.tenant_id,p.principal_id,p.app_code)=(r.tenant_id,r.principal_id,r.app_code)
                   and jsonb_typeof(r.guard_ctx->'roles')='array' and jsonb_typeof(r.guard_ctx->'attributes')='object'
                   and (r.guard_ctx-'snapshotAt')=(p.guard_ctx-'snapshotAt')
                where r.id=? and r.status=?
                  and not jsonb_exists(r.snapshot->'chatSession','readOnlyReplay')
                  and exists(select 1 from engine.tool_call c
                      cross join lateral jsonb_array_elements(case when jsonb_typeof(r.snapshot#>'{config,tools}')='array'
                          then r.snapshot#>'{config,tools}' else '[]'::jsonb end) tool
                      where c.run_id=p.id and tool->>'code'=c.skill_code
                        and tool->>'skillVersionId'=c.skill_version_id::text and tool->>'contractDigest'=trim(c.skill_contract_sha256)
                        and tool#>'{execution,readonly}'='true'::jsonb and tool#>'{execution,sideEffect}'='false'::jsonb)
                  and not exists(select 1 from engine.tool_call n where n.run_id=r.id)
                  and not exists(select 1 from engine.run_authority a where a.run_id in (r.id,p.id))
                """,Long.class,run.get("id"),expectedStatus);
        return prior.size() == 1 ? prior.getFirst() : null;
    }

    public static String observedAt(JdbcTemplate db, Map<String,Object> run) {
        var prior=priorRun(db,run,"SUCCEEDED");
        return prior==null ? null : singleReadReceipt(db,prior);
    }

    public record Restatement(String at,String question,String answer,String count,String fixedAccountAnswer) {
        public List<Map<String,Object>> history() {
            String instruction="这是对上一轮已授权结果的纯复述。本轮未重新查询。只可引用上一轮回答与该次实际回执，"
                    +"不得声称已刷新、调用工具或执行操作。上一轮只读查询完成时间（UTC）为 "+at+"。";
            if (count!=null) instruction+=" 上一轮回执确认的数量为 "+count+"。";
            if (fixedAccountAnswer!=null) instruction+=" "+FixedAccountCounts.INSTRUCTION;
            return List.of(Map.of("role","user","content",question),Map.of("role","assistant","content",fixedAccountAnswer==null ? answer : fixedAccountAnswer),
                    Map.of("role","system","content",instruction));
        }
        public String fallback() {
            if (fixedAccountAnswer!=null) return fixedAccountAnswer;
            return count==null ? "上一轮回答："+answer : "上次查询时的数量为 "+count+"。";
        }
    }

    /** Only the immediately prior authorised answer and a numeric aggregate may be re-presented. */
    public static Restatement forExecution(JdbcTemplate db,Map<String,Object> run) {
        var prior=priorRun(db,run,"RUNNING");
        if (prior==null) return null;
        String at=singleReadReceipt(db,prior);
        if (at==null) return null;
        var facts=db.queryForMap("""
            select t.inputs->>'message' as question,r.output->>'text' as answer,
              case when jsonb_typeof(c.result#>'{structured,total}')='number' then c.result#>>'{structured,total}'
                   when jsonb_typeof(c.result#>'{structured,count}')='number' then c.result#>>'{structured,count}' end as amount
            from engine.run r join engine.chat_turn t on t.run_public_id=r.public_id
               and t.session_id=r.snapshot#>>'{chatSession,sessionId}' and t.turn_no::text=r.snapshot#>>'{chatSession,turnNo}'
            join engine.tool_call c on c.run_id=r.id where r.id=?
            """,prior);
        if (!(facts.get("answer") instanceof String answer) || answer.isBlank()
                || !(facts.get("question") instanceof String question) || question.isBlank()) return null;
        String count = facts.get("amount") instanceof String amount && amount.matches("[0-9]{1,20}") ? amount : null;
        return new Restatement(at,question,answer,count,FixedAccountCounts.direct(db,prior,true));
    }
}
