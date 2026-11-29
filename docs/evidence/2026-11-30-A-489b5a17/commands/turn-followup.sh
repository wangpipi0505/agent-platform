set -eu
sandbox=/home/agent-platform/r22-candidates/cand-20261127-489b5a17/full-20261130-a
prefix=agent-platform-s4-489b5a17
test -e "$sandbox/.s4-namespace"
docker run --rm -i --network "container:$prefix-pg" -v "$sandbox:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE'
import fs from 'node:fs';
import crypto from 'node:crypto';
import {setTimeout as sleep} from 'node:timers/promises';
const root='http://127.0.0.1:18090', app='r22e2-real-v2';
const accounts=JSON.parse(fs.readFileSync('identities.json'));
const sessions='/v1/apps/'+app+'/sessions';
async function api(role,method,path,body){
  const res=await fetch(root+path,{method,signal:AbortSignal.timeout(30000),headers:{Authorization:'Bearer '+accounts[role].token,'Content-Type':'application/json'},body:body===undefined?undefined:JSON.stringify(body)});
  const value=await res.json().catch(()=>({code:'NON_JSON'}));
  console.log(JSON.stringify({role,method,path,http:res.status,code:value.code,traceId:value.traceId}));
  return {status:res.status, code:value.code, data:value.data, trace:value.traceId};
}
function ck(label,yes,details={}){console.log(JSON.stringify({label,pass:!!yes,...details})); if(!yes) throw Error(label);}
const sid='s_de4fbc17357444b19f82193f7eb0e5da',path=sessions+'/'+sid;
const detail=await api('USER','GET',path);
console.log(JSON.stringify({watermark:detail.data?.eventWatermark,turns:detail.data?.turns?.map(t=>({turn:t.turnNo,state:t.state??t.runStatus??t.status,run:t.runId})),messages:detail.data?.messages?.map(m=>m.role)}));
const events=await api('USER','GET',path+'/events?afterSeq=0');
console.log(JSON.stringify({events:events.data?.events?.map(e=>({seq:e.seq,type:e.type})),watermark:events.data?.nextAfterSeq}));
const next=await api('USER','POST',path+'/turns',{requestId:crypto.randomUUID(),inputs:{message:'Reply with OK.'}});
console.log(JSON.stringify({nextHttp:next.status,nextCode:next.code,acceptedRun:next.data?.runId}));
NODE
docker exec -i agent-platform-s4-489b5a17-pg psql -XAt -v ON_ERROR_STOP=1 -U agentplat -d s4_e2e <<'SQL'
select now(),r.public_id,r.status,n.status,a.status,extract(epoch from now()-n.lease_until)::int as seconds_past_lease,
(select count(*) from model.call_log m where m.run_id=r.public_id) as sends,
(select count(*) from engine.session_event e where e.session_id='s_de4fbc17357444b19f82193f7eb0e5da' and e.type='turn/end') as ended
from engine.run r join engine.node_instance n on n.run_id=r.id left join engine.attempt a on a.node_instance_id=n.id where r.public_id='r_3645b36da8b34f2ab709755957a8e123';
SQL
