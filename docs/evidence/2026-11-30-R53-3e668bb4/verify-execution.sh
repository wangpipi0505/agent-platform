set -eu
cd /home/agent-platform/r22-candidates/cand-20261130-3e668bb4/formal-a
p=agent-platform-s4-3e668bb4
docker run --rm -i --network "container:$p-pg" -v "$PWD:/result" -w /result node:22-bookworm-slim node --input-type=module <<'NODE'
import fs from 'node:fs';
import crypto from 'node:crypto';
import {setTimeout as sleep} from 'node:timers/promises';
const accounts=JSON.parse(fs.readFileSync('identities.json'));
const app='r22e2-real-v2', tag=crypto.randomUUID(), planId='r53-'+tag.slice(0,8);
async function call(method,path,body) {
 const r=await fetch('http://127.0.0.1:18090'+path,{method,headers:{Authorization:'Bearer '+accounts.ADMIN.token,'Content-Type':'application/json'},body:body&&JSON.stringify(body),signal:AbortSignal.timeout(65000)});
 const e=await r.json(); if(r.status!==200) throw Error(JSON.stringify({method,path,status:r.status,code:e.code,trace:e.traceId}));
 return e.data;
}
const task=await call('POST','/v1/apps/'+app+'/tasks',{requestId:tag,mode:'PLAN',goal:'Reply with the public greeting hello.',inputs:{}});
const route='/v1/tasks/'+task.taskId;
const steps=[['root',[]],['left',['root']],['right',['root']],['join',['left','right']]].map(([stepId,dependsOn])=>({stepId,dependsOn,kind:'MODEL',targetRef:'model:deepseek-flash',inputBindings:{message:'Give a one-word public greeting.'}}));
const rev=await call('POST',route+'/plans',{planId,baseRevision:0,patch:{steps}});
if(rev.validationStatus!=='VALID')throw Error(JSON.stringify(rev.diagnostics));
const digest=rev.digest;
const confirmation=await call('POST',route+'/plans/'+planId+'/revisions/1/confirm',{requestId:tag,digest});
const body={planId,digest,revision:1,requestId:'r53-ex-'+tag};
const receipt=await call('POST',route+'/execute',body), child=receipt.executionTaskId;
console.log(JSON.stringify({parent:task.taskId,child,confirmation:confirmation.confirmSeq,pinned:digest===receipt.pinnedDigest}));
fs.writeFileSync('r53-task.json',JSON.stringify({parent:task.taskId,child,planId,digest}));
const other=await Promise.all([call('POST',route+'/execute',body),call('POST',route+'/execute',body)]);
if(other.some(r=>r.executionTaskId!==child))throw Error('replay diverged');
let previous='',d;
for(let i=0;i<130;i++) {
 d=await call('GET','/v1/tasks/'+child);
 if(previous!==d.state){console.log(JSON.stringify({poll:i+1,state:d.state}));previous=d.state;}
 if(['SUCCEEDED','FAILED','CANCELLED'].includes(d.state))break;
 await sleep(1500);
}
const final=await call('POST',route+'/execute',body);
console.log(JSON.stringify({state:d.state,replays:3,sameChild:final.executionTaskId===child,steps:d.steps?.map(s=>({id:s.stepId,state:s.state,reason:s.reasonCode}))}));
NODE
child=$(python3 -c 'import json;print(json.load(open("r53-task.json"))["child"])')
docker exec -i "$p-pg" psql -XAt -v ON_ERROR_STOP=1 -v child="$child" -U agentplat -d s4_e2e <<'SQL'
select json_build_object('step',s.step_id,'state',s.state,'dispatch',d.state,'generation',d.generation,'run',r.public_id,'runState',r.status,'stop',r.stop_reason,'reason',s.reason_code,'modelCalls',count(m.id),'digest',s.result_digest,'ref',s.committed_result_ref)
from engine.task t join engine.task_step s on s.task_id=t.id join engine.task_dispatch d using(task_id,step_id)
left join engine.run r on r.id=s.run_id left join model.call_log m on m.run_id=r.public_id where t.public_id=:'child'
group by s.step_id,s.state,d.state,d.generation,r.public_id,r.status,r.stop_reason,s.reason_code,s.result_digest,s.committed_result_ref order by s.step_id;
select json_build_object('seq',e.seq,'type',e.type,'step',e.payload->>'stepId','state',e.payload->>'state')
from engine.task_event e join engine.task t on t.id=e.task_id where t.public_id=:'child' order by e.seq;
select json_build_object('receipts',count(*),'error',max(c.error_code),'childState',max(t.state),'parentState',max(p.state),'receiptMatches',bool_and(c.result_digest=t.result_digest and c.result_ref=t.result_ref and c.candidate_revision_id=t.selected_plan_revision_id),'digest',max(c.result_digest))
from engine.task t join engine.task p on p.id=t.parent_task_id left join engine.subtask_receipt c on c.child_task_id=t.id where t.public_id=:'child';
SQL
