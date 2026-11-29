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
const report=JSON.parse(fs.readFileSync('m5-3-e2e-report.json'));
const tag=crypto.randomUUID();
const taskUrl='/v1/apps/'+app+'/tasks';
for(let i=0;i<3;i++){
 const token=tag+'-'+i,planId='p-'+token.substring(0,8)+'-'+i;
 const accept=await api('ADMIN','POST',taskUrl,{requestId:token,mode:'PLAN',goal:'Prepare an isolated text-only regression plan.',inputs:{}});
 if(accept.status!==200) break;
 const taskId=accept.data.taskId;
 const route='/v1/tasks/'+taskId+'/plans';
 const revision=await api('ADMIN','POST',route,{planId,baseRevision:0,patch:{steps:[{stepId:'first',kind:'MODEL',targetRef:'model:deepseek-flash',dependsOn:[],inputBindings:{}}]}});
 if(revision.status!==200) break;
 const action=route+'/'+planId+'/revisions/1/confirm', body={requestId:token,digest:revision.data.digest};
 const initial=await api('ADMIN','POST',action,body);
 const again=await api('ADMIN','POST',action,body);
 console.log(JSON.stringify({iteration:i+1,taskId,confirmSeq:initial.data?.confirmSeq,replaySeq:again.data?.confirmSeq,match:initial.status===200&&again.status===200&&initial.data?.confirmSeq===again.data?.confirmSeq}));
}

NODE
