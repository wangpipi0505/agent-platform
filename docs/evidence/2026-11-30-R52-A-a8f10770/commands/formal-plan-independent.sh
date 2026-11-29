set -eu
cd /home/agent-platform/r22-candidates/cand-20261130-a8f10770/formal-a
prefix=agent-platform-s4-a8f10770
docker run --rm -i --network "container:$prefix-pg" -v "$PWD:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE' > r52-plan-progression.json
import fs from 'node:fs';import crypto from 'node:crypto';import {setTimeout as sleep} from 'node:timers/promises';
const ids=JSON.parse(fs.readFileSync('identities.json','utf8')),host='http://127.0.0.1:18090',sessions='/v1/apps/r22e2-real-v2/sessions';
async function http(role,method,path,body){
const res=await fetch(host+path,{method,headers:{Authorization:'Bearer '+ids[role].token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(25000)});
const x=await res.json().catch(()=>({}));return {http:res.status,code:x.code,trace:x.traceId,data:x.data};}

const requestId='ft-plan-'+crypto.randomUUID(),planId='p-'+crypto.randomUUID().slice(0,8),tasks='/v1/apps/r22e2-real-v2/tasks';
async function call(method,path,body) {const v=await http('ADMIN',method,path,body);if(v.http!==200)throw Error(method+' '+path+' '+v.http+' '+v.code);return v;}
const t=await call('POST',tasks,{requestId,mode:'PLAN',goal:'Reply with a short public greeting.',inputs:{}});
const route='/v1/tasks/'+t.data.taskId;
const revision=await call('POST',route+'/plans',{planId,baseRevision:0,patch:{steps:[{stepId:'first',kind:'MODEL',targetRef:'model:deepseek-flash',dependsOn:[],inputBindings:{}}]}});
if(revision.data.validationStatus!=='VALID')throw Error('invalid revision');
const digest=revision.data.digest;
const confirmed=await call('POST',route+'/plans/'+planId+'/revisions/1/confirm',{requestId,digest});
const exec=await call('POST',route+'/execute',{planId,revision:1,digest,requestId:'exec-'+requestId});
console.log(JSON.stringify({task:t.data.taskId,planId,revision:1,kind:'MODEL',confirmed:confirmed.data.confirmSeq,executionTaskId:exec.data.executionTaskId,pinnedDigestMatches:digest===exec.data.pinnedDigest,trace:exec.trace}));
NODE
cat r52-plan-progression.json
