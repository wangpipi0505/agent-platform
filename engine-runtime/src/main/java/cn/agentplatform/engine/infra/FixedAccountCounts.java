package cn.agentplatform.engine.infra;

import cn.agentplatform.common.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** The fixed platform connector reads its own confirmation queue, not the viewer's personal queue. */
public final class FixedAccountCounts {
    private FixedAccountCounts() {}
    public static final String CODE="ap-get-confirmation-counts";
    public static final String MODE="FIXED_CONNECTION_ACCOUNT";
    public static final String INSTRUCTION="确认中心工具使用固定接入账号。其四类计数只代表接入账号可见的事项，不能称为当前登录用户或用户本人的待办。个人数量须由当前登录人直接读取。";
    public static boolean declared(JsonNode tool) {
        if (!CODE.equals(tool.path("code").asText()) || !tool.at("/execution/readonly").isBoolean()
                || !tool.at("/execution/readonly").booleanValue() || !tool.at("/execution/sideEffect").isBoolean()
                || tool.at("/execution/sideEffect").booleanValue()) return false;
        var c=tool.path("contract");
        if (!"BEARER".equals(c.path("authScheme").asText()) || !"GET".equals(c.path("httpMethod").asText())
                || !c.path("authRef").asText().startsWith("vault:")) return false;
        try {
            var uri=URI.create(c.path("endpoint").asText());
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost()!=null
                    && List.of("127.0.0.1","localhost","api-gateway","gateway").contains(uri.getHost())
                    && uri.getUserInfo()==null && uri.getFragment()==null && "/admin/confirmation-center/counts".equals(uri.getPath()) && uri.getRawQuery()==null;
        } catch (IllegalArgumentException invalid) {return false;}
    }

    public static String text(JsonNode envelope,boolean previous) {
        var data=envelope.path("data");
        String lead=previous ? "上轮接入账号可见的待办" : "接入账号可见的待办";
        if ("OK".equals(envelope.path("code").asText()) && data.isObject()) {
            var keys=List.of("publishReview","highRisk","planConfirmation","draftMemory","total");
            boolean valid=keys.stream().allMatch(k->data.path(k).isIntegralNumber() && data.path(k).canConvertToInt() && data.path(k).asInt()>=0);
            if (valid && keys.subList(0,4).stream().mapToLong(k->data.path(k).asInt()).sum()==data.path("total").asLong())
                return lead+"合计 "+data.path("total").asInt()+" 项。\n\n| 类别 | 数量 |\n| --- | ---: |\n"
                    +"| 发布评审 | "+data.path("publishReview").asInt()+" |\n| 高危确认 | "+data.path("highRisk").asInt()+" |\n"
                    +"| 计划确认 | "+data.path("planConfirmation").asInt()+" |\n| 草稿记忆 | "+data.path("draftMemory").asInt()+" |";
        }
        return "接入账号的四类待办计数暂时无法核实。";
    }

    static boolean combined(String question) {
        return question.matches("(?is).*(另外|同时|顺便|然后|还[要请需]|指南|指引|教程|步骤|如何|怎么|怎样|操作流程|分别|以及|并(?:请|查|说|告|教|列|给|提|解|帮)|\\band\\b|\\bhow\\b).*");
    }

    /** Keep independently-labelled facts or guidance from a compound answer. The source count is server-owned. */
    public static String present(String answer,String verified,String question,boolean otherTool) {
        if ((!otherTool && !combined(question)) || answer.isBlank()) return verified;
        var retained=new java.util.ArrayList<String>();
        var lines=answer.split("\\R");
        for (int index=0;index<lines.length;index++) {
            String line=lines[index];
            String trimmed=line.strip();
            if (trimmed.startsWith("|")) {
                String labels=".*(发布评审|高危确认|计划确认|草稿记忆|待办|待审批).*";
                boolean isHeader=index+2<lines.length && lines[index+1].strip().matches("[|\\s:\\-]+") && lines[index+2].matches(labels);
                boolean isDivider=trimmed.matches("[|\\s:\\-]+") && index+1<lines.length && lines[index+1].matches(labels);
                if (trimmed.matches(labels) || isHeader || isDivider) continue;
                retained.add(line);
                continue;
            }

            StringBuilder remainder=new StringBuilder();
            for (String part:line.split("(?<=[。！？；;，])|(?<=\\.)\\s+(?=[A-Z])")) {
                String plain=part.replaceAll("[#>*_\u0060]","").strip().replaceFirst("^\\d+[.、)]\\s*","");
                boolean queue=plain.matches("(?is).*(待办|待处理(?:事项|任务|审批)|待审批|待(?:你|您|我|登录人)?确认|确认中心|发布评审|高危确认|计划确认|草稿记忆|your (?:pending|queue)|pending (?:items|approvals)).*");
                boolean quantity=plain.matches("(?is).*(?:\\d|[零一二两三四五六七八九十百千万]+\\s*[条项个件]|为零|没有|暂无|无待|未有|empty|none|no pending).*");
                boolean vague=plain.matches("(?is)(?:你|您|我|该账号|当前登录人|用户|目前|当前|本次|上轮|您当前|你当前|您目前|你目前|待办)?\\s*(?:的)?(?:共有|总计|总数|合计|现有|有|没有|暂无|为|是)?\\s*(?:\\d+|零|没有|暂无)\\s*(?:[项个条件]|items?)?[。；;！!，,\\s]*");
                boolean heading=plain.matches("(?is)(?:(?:你|您|我|当前登录账号|当前用户|个人|我的|你的|您的)(?:的|当前|目前)?\\s*)?(?:待办(?:事项)?|待审批|待确认)(?:统计|计数|总数|数量|情况|清单|明细)?[：:\\s]*");
                if (!(queue && quantity) && !vague && !heading) remainder.append(part);
            }
            if (!remainder.toString().isBlank()) retained.add(remainder.toString());
        }
        String rest=String.join("\n",retained).strip();
        return rest.isBlank() ? verified : verified+"\n\n"+rest;
    }

    public static boolean claimsPersonalQuantity(JsonNode value) {
        if (value.isTextual()) {
            String claim=value.asText();
            return claim.matches("(?is).*(?:(?:你|您|我|本人|当前登录人|当前用户|个人).{0,35}(?:待办|审批|待确认|待处理)|待(?:你|您|我)确认|your (?:queue|pending)).*")
                    && claim.matches("(?is).*(?:\\d|零|没有|暂无|无待|none|empty).*");
        }
        var fields=value.fields();
        while(fields.hasNext()) {
            var field=fields.next();
            if (field.getKey().matches("(?is).*(?:(?:my|viewer|personal|user)(?:Pending|Queue)|(?:我的|本人|登录人)(?:待办|待审批)).*")
                    || claimsPersonalQuantity(field.getValue())) return true;
        }
        if (value.isArray()) for (JsonNode element:value) if (claimsPersonalQuantity(element)) return true;
        return false;
    }

    public static String direct(JdbcTemplate db,long id,boolean previous) {
        var rows=db.queryForList("""
                select tool,c.result->'structured' as envelope,r.inputs->>'message' as question,r.output->>'text' as answer,
                    (select count(*) from engine.tool_call other where other.run_id=r.id and other.skill_code<>c.skill_code)>0 as other,
                    c.status='SUCCEEDED' and not c.is_mock and c.result->'isMock'='false'::jsonb
                    and coalesce(c.result->'error','null'::jsonb)='null'::jsonb and (select count(*)=1 and bool_and(
                        e.data#>>'{meta,status}'='SUCCEEDED' and coalesce(e.data->>'synthetic','false')='false'
                        and coalesce(e.data->>'semantic','')<>'UNKNOWN' and coalesce(e.data#>>'{meta,isMock}','false')='false'
                        and coalesce(e.data->>'isMock','false')='false') from engine.session_event e
                        where e.session_id=r.snapshot#>>'{chatSession,sessionId}' and e.type='tool/result' and e.data->>'callId'=c.id::text) as real
                from engine.run r join engine.tool_call c on c.run_id=r.id and c.skill_code=?
                cross join lateral jsonb_array_elements(case when jsonb_typeof(r.snapshot#>'{config,tools}')='array'
                    then r.snapshot#>'{config,tools}' else '[]'::jsonb end) tool
                where r.id=? and r.trigger_type='CHAT' and tool->>'code'=c.skill_code and tool->>'skillVersionId'=c.skill_version_id::text
                    and tool->>'contractDigest'=trim(c.skill_contract_sha256)
                    and not exists(select 1 from engine.run_authority a where a.run_id=r.id)
                """,CODE,id);
        if (rows.isEmpty() || !declared(TraceStore.json(rows.getFirst().get("tool")))) return null;
        var row=rows.getFirst();
        String verified=text(rows.size()==1 && Boolean.TRUE.equals(row.get("real")) ? TraceStore.json(row.get("envelope")) : Json.object(),previous);
        return previous ? verified : present(java.util.Objects.toString(row.get("answer"),""),verified,
                java.util.Objects.toString(row.get("question"),""),Boolean.TRUE.equals(row.get("other")));
    }

    public static String forStored(JdbcTemplate db,Map<String,Object> run) {
        if (!"SUCCEEDED".equals(run.get("status")) || !"CHAT".equals(run.get("trigger_type"))) return null;
        var output=TraceStore.json(run.get("output"));
        if (MODE.equals(output.path("confirmationAccountScope").asText())) return output.path("text").asText();
        var snapshot=TraceStore.json(run.get("snapshot"));
        if (!snapshot.path("chatSession").has("sessionId") || !java.util.stream.StreamSupport.stream(
                snapshot.at("/config/tools").spliterator(),false).anyMatch(FixedAccountCounts::declared)) return null;
        String direct=direct(db,TraceStore.number(run,"id"),false);
        if (direct!=null) return direct;
        var previous=PreviousQuery.priorRun(db,run,"SUCCEEDED");
        return previous==null ? null : direct(db,previous,true);
    }

    /** Project only an owner-bound ordinary session message. Never rewrite the audit event. */
    public static JsonNode message(JdbcTemplate db,String session,String code,String tenant,String principal,JsonNode data) {
        if (!data.path("runId").isTextual() || MODE.equals(data.path("confirmationAccountScope").asText())) return data;
        var rows=db.queryForList("""
                select r.id,r.status,r.trigger_type,r.inputs,r.snapshot,r.output from engine.chat_turn t join engine.run r on r.public_id=t.run_public_id
                join engine.chat_session s on s.public_id=t.session_id and (s.tenant_id,s.principal_id,s.app_code)=(r.tenant_id,r.principal_id,r.app_code)
                where t.session_id=? and r.public_id=? and r.app_code=? and r.tenant_id=? and r.principal_id=?
                    and r.snapshot#>>'{chatSession,sessionId}'=t.session_id and r.snapshot#>>'{chatSession,turnNo}'=t.turn_no::text
                    and r.snapshot#>'{config,tools}' @> '[{"code":"ap-get-confirmation-counts"}]'::jsonb
                    and not exists(select 1 from engine.run_authority a where a.run_id=r.id)
                """,session,data.path("runId").asText(),code,tenant,principal);
        if (rows.size()!=1) return data;
        String text=forStored(db,rows.getFirst());
        if (text==null) return data;
        ObjectNode projected=data.deepCopy();
        return projected.put("content",text).put("confirmationAccountScope",MODE);
    }
}
