set -eu
cd /home/agent-platform/r22-candidates/cand-20261130-a8f10770/formal-a
prefix=agent-platform-s4-a8f10770
test -s r52-plan-progression.json
id=$(python3 -c 'import json;print(json.load(open("r52-plan-progression.json"))["executionTaskId"])')
first=$(python3 -c 'import json;print(next(x["facts"]["executionTaskId"] for x in json.load(open("m5-3-e2e-report.json"))["results"] if x["id"]=="S2"))')
docker exec -i "$prefix-pg" psql -XAt -U agentplat -d s4_e2e -v ON_ERROR_STOP=1 -v id="$id" -v first="$first" <<'SQL'
select t.public_id,t.state,t.role,t.purpose,extract(epoch from now()-t.created_at)::int as age_seconds,
 (select count(*) from engine.plan_confirmation c where c.plan_revision_id=t.selected_plan_revision_id),
 (select string_agg(p.kind,',' order by p.step_id) from engine.plan_step p where p.plan_revision_id=t.selected_plan_revision_id),
 (select count(*) from engine.task_step s where s.task_id=t.id),
 (select count(*) from engine.task_dispatch d where d.task_id=t.id),
 (select count(*) from engine.task_event e where e.task_id=t.id)
from engine.task t where t.public_id in (:'id',:'first') order by t.id;
select t.role,t.state,d.state,count(*) from engine.task_dispatch d join engine.task t on t.id=d.task_id group by 1,2,3 order by 1,2,3;
SQL
docker run --rm -i --network "container:$prefix-pg" -v "$PWD:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE'
import fs from 'node:fs';import crypto from 'node:crypto';import {setTimeout as sleep} from 'node:timers/promises';
const ids=JSON.parse(fs.readFileSync('identities.json','utf8')),host='http://127.0.0.1:18090',sessions='/v1/apps/r22e2-real-v2/sessions';
async function http(role,method,path,body){
const res=await fetch(host+path,{method,headers:{Authorization:'Bearer '+ids[role].token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(25000)});
const x=await res.json().catch(()=>({}));return {http:res.status,code:x.code,trace:x.traceId,data:x.data};}

const report=JSON.parse(fs.readFileSync('r52-plan-progression.json','utf8')),p='/v1/tasks/'+report.executionTaskId;
for (const path of [p,p+'/events?afterSeq=0']){const v=await http('ADMIN','GET',path);console.log(JSON.stringify({path,http:v.http,trace:v.trace,state:v.data?.state,role:v.data?.role,events:v.data?.events?.length}));}
NODE
