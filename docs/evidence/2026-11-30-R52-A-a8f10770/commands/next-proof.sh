set -eu
cd /home/agent-platform/r22-candidates/cand-20261130-a8f10770/r52-current
prefix=agent-platform-s4-a8f10770
docker run --rm -i --network "container:$prefix-pg" -v "$PWD:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE'
import fs from 'node:fs';import crypto from 'node:crypto';import {setTimeout as sleep} from 'node:timers/promises';
const ids=JSON.parse(fs.readFileSync('identities.json','utf8')),host='http://127.0.0.1:18090',sessions='/v1/apps/r22e2-real-v2/sessions';
async function http(role,method,path,body){
const res=await fetch(host+path,{method,headers:{Authorization:'Bearer '+ids[role].token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(25000)});
const x=await res.json().catch(()=>({}));return {http:res.status,code:x.code,trace:x.traceId,data:x.data};}

const r=JSON.parse(fs.readFileSync('r52-failure.json')),p=sessions+'/'+r.sid;
const before=await http('USER','GET',p+'/events?afterSeq=0');
const cursor=before.data.events.at(-1).seq;
const t=await http('USER','POST',p+'/turns',{requestId:crypto.randomUUID(),inputs:{message:'Reply with the word OK.'}});
console.log(JSON.stringify({sid:r.sid,run:t.data?.runId,trace:t.trace,status:t.http,cursor}));if(t.http!==200)throw Error(t.code);
for(let i=0;i<65;i++){const e=await http('USER','GET',p+'/events?afterSeq='+cursor);
const end=e.data?.events.find(e=>e.type==='turn/end'),answer=e.data?.events.find(e=>e.type==='assistant/message');
if(end){console.log(JSON.stringify({status:end.data.status,reason:end.data.reason,assistant:!!answer,seq:end.seq,trace:e.trace}));if(!answer||end.data.status!=='SUCCEEDED')throw Error('positive chat incomplete');break}
if(i===64)throw Error('missing turn/end');await sleep(1000);}
NODE
docker exec -i "$prefix-pg" psql -XAt -v ON_ERROR_STOP=1 -U agentplat -d s4_e2e -v sid="$(python3 -c 'import json;print(json.load(open("r52-failure.json"))["sid"])')" <<'SQL'
select t.turn_no,r.public_id,r.status,r.stop_reason,v.status,t.interruption_reason,a.blocked_reason,
(select count(*) from model.call_log m where m.run_id=r.public_id), (select string_agg(m.status||'/'||coalesce(m.error_code,''),',') from model.call_log m where m.run_id=r.public_id),
(select count(*) from engine.session_event e where e.session_id=t.session_id and e.type='turn/end' and e.data->>'turn'=t.turn_no::text)
from engine.chat_turn t join engine.chat_turn_state v using(session_id,turn_no) join engine.run r on r.public_id=t.run_public_id join engine.run_authority a on a.run_id=r.id where t.session_id=:'sid' order by t.turn_no;
SQL
