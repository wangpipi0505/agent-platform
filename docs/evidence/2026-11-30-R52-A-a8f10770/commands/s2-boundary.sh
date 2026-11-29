set -eu
cd /home/agent-platform/r22-candidates/cand-20261130-a8f10770/r52-current
prefix=agent-platform-s4-a8f10770
test -f .s4-namespace
docker run --rm -i --network "container:$prefix-pg" -v "$PWD:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE' > r52-s2-confirm.json
import fs from 'node:fs';import crypto from 'node:crypto';import {setTimeout as sleep} from 'node:timers/promises';
const ids=JSON.parse(fs.readFileSync('identities.json','utf8')),host='http://127.0.0.1:18090',sessions='/v1/apps/r22e2-real-v2/sessions';
async function http(role,method,path,body){
const res=await fetch(host+path,{method,headers:{Authorization:'Bearer '+ids[role].token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(25000)});
const x=await res.json().catch(()=>({}));return {http:res.status,code:x.code,trace:x.traceId,data:x.data};}
const requestId='r52s2-'+crypto.randomUUID(),planId='p-'+crypto.randomUUID().slice(0,12);
const accept=await http('ADMIN','POST','/v1/apps/r22e2-real-v2/tasks',{requestId,mode:'PLAN',goal:'Prepare a test plan.',inputs:{}});
if(accept.http!==200)throw Error('accept '+accept.code);
const url='/v1/tasks/'+accept.data.taskId+'/plans';
const v=await http('ADMIN','POST',url,{planId,baseRevision:0,patch:{steps:[{stepId:'first',kind:'MODEL',targetRef:'model:deepseek-flash',dependsOn:[],inputBindings:{}}]}});
if(v.http!==200)throw Error('revision '+v.code);
const path=url+'/'+planId+'/revisions/1/confirm', body={requestId,digest:v.data.digest};
const initial=await http('ADMIN','POST',path,body);
if(initial.http!==200||initial.data?.confirmSeq!==1)throw Error('initial confirm '+initial.code);
console.log(JSON.stringify({path,body,taskId:accept.data.taskId,initial:initial.http,confirmSeq:initial.data.confirmSeq,trace:initial.trace}));
NODE
cat r52-s2-confirm.json
since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
test -n "$(docker inspect -f '{{index .Config.Labels "agent-platform.s4-owner"}}' "$prefix-authority")"
docker pause "$prefix-authority" >/dev/null
trap 'docker unpause "$prefix-authority" >/dev/null || true' EXIT
docker run --rm -i --network "container:$prefix-pg" -v "$PWD:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE'
import fs from 'node:fs';import crypto from 'node:crypto';import {setTimeout as sleep} from 'node:timers/promises';
const ids=JSON.parse(fs.readFileSync('identities.json','utf8')),host='http://127.0.0.1:18090',sessions='/v1/apps/r22e2-real-v2/sessions';
async function http(role,method,path,body){
const res=await fetch(host+path,{method,headers:{Authorization:'Bearer '+ids[role].token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(25000)});
const x=await res.json().catch(()=>({}));return {http:res.status,code:x.code,trace:x.traceId,data:x.data};}
const x=JSON.parse(fs.readFileSync('r52-s2-confirm.json','utf8')),t=Date.now();
const a=await http('ADMIN','POST',x.path,x.body);console.log(JSON.stringify({http:a.http,code:a.code,trace:a.trace,elapsedMs:Date.now()-t,seq:a.data?.confirmSeq}));
if(a.http!==503||a.code!=='IAM_AUTHORITY_UNAVAILABLE')throw Error('unexpected replay result');
NODE
docker unpause "$prefix-authority" >/dev/null
trap - EXIT
sleep 1
docker run --rm -i --network "container:$prefix-pg" -v "$PWD:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE'
import fs from 'node:fs';import crypto from 'node:crypto';import {setTimeout as sleep} from 'node:timers/promises';
const ids=JSON.parse(fs.readFileSync('identities.json','utf8')),host='http://127.0.0.1:18090',sessions='/v1/apps/r22e2-real-v2/sessions';
async function http(role,method,path,body){
const res=await fetch(host+path,{method,headers:{Authorization:'Bearer '+ids[role].token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(25000)});
const x=await res.json().catch(()=>({}));return {http:res.status,code:x.code,trace:x.traceId,data:x.data};}
const x=JSON.parse(fs.readFileSync('r52-s2-confirm.json','utf8')),t=Date.now();
const a=await http('ADMIN','POST',x.path,x.body);console.log(JSON.stringify({http:a.http,code:a.code,trace:a.trace,elapsedMs:Date.now()-t,seq:a.data?.confirmSeq}));
if(a.http!==200||a.data?.confirmSeq!==1)throw Error('unexpected replay result');
NODE
docker logs --since "$since" "$prefix-gateway" 2>&1 | grep -o 'IAM_HTTP_UNAVAILABLE trace=[^ ]* hop=[^ ]* upstreamStatus=[^ ]* elapsedMs=[0-9]* deadlineMs=[0-9]* reason=[A-Za-z]*' || true
docker exec -i "$prefix-pg" psql -XAt -U agentplat -d s4_e2e -v ON_ERROR_STOP=1 -v id="$(python3 -c 'import json;print(json.load(open("r52-s2-confirm.json"))["body"]["requestId"])')" <<'SQL'
select count(*),min(confirm_seq),max(confirm_seq) from engine.plan_confirmation where confirm_request_id=:'id';
SQL
