set -eu
sandbox=/home/agent-platform/r22-candidates/cand-20261130-a8f10770/formal-a
prefix=agent-platform-s4-a8f10770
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
const one=await api('USER','POST',sessions,{}),two=await api('USER','POST',sessions,{}),other=await api('ADMIN','POST',sessions,{});
ck('FT-SES-01 fixtures',one.status===200&&two.status===200&&other.status===200);
const id=one.data.sessionId, path=sessions+'/'+id;
const list=await api('USER','GET',sessions+'?mine=true&limit=200'),list2=await api('USER','GET',sessions+'?mine=true&limit=200');
const ids=x=>x.data?.sessions?.map(row=>row.sessionId)||[];
ck('FT-SES-01 owner and order',list.status===200&&ids(list).includes(id)&&ids(list).includes(two.data.sessionId)&&!ids(list).includes(other.data.sessionId)&&JSON.stringify(ids(list))===JSON.stringify(ids(list2)),{ids:ids(list)});
const p1=await api('USER','GET',sessions+'?mine=true&limit=1');
ck('FT-SES-01 first page',p1.status===200&&ids(p1).length===1&&!!p1.data?.nextBefore);
const p2=await api('USER','GET',sessions+'?mine=true&limit=1&before='+encodeURIComponent(p1.data.nextBefore));
ck('FT-SES-01 exclusive cursor',p2.status===200&&ids(p2).length===1&&ids(p2)[0]!==ids(p1)[0]);
const lim=await api('USER','GET',sessions+'?mine=true&limit=201');
ck('FT-SES-01 upper bound',lim.status===400&&lim.code==='SESSION_LIST_LIMIT_INVALID');
const marker='你好，星空🌙', req={requestId:crypto.randomUUID(),inputs:{message:'请只输出以下文本：'+marker}};
const start=await api('USER','POST',path+'/turns',req);
ck('FT-SES-02 turn accepted',start.status===200&&!!start.data?.runId,{sessionId:id,runId:start.data?.runId});
let jsonEvents=[];
for(let n=0;n<40;n++){
 const events=await api('USER','GET',path+'/events?afterSeq=0');
 ck('event list available',events.status===200);
 jsonEvents=events.data.events;
 if(jsonEvents.some(e=>/end|finish|complet/i.test(e.type))) break;
 await sleep(1500);
}
console.log(JSON.stringify({eventTypes:jsonEvents.map(e=>[e.seq,e.type]),sessionId:id}));
const watermark=jsonEvents.at(-1)?.seq;
ck('FT-SES-02 events produced',jsonEvents.length>1&&watermark>1);
const cursor=jsonEvents[0].seq;
const after=await api('USER','GET',path+'/events?afterSeq='+cursor);
ck('FT-SES-03 exclusive cursor',after.status===200&&after.data.nextAfterSeq===watermark&&JSON.stringify(after.data.events.map(e=>e.seq))===JSON.stringify(jsonEvents.filter(e=>e.seq>cursor).map(e=>e.seq)));
async function stream(from,want){
 const ac=new AbortController(),timer=setTimeout(()=>ac.abort(),22000);const frames=[];
 try {
 const r=await fetch(root+path+'/events/stream',{headers:{Authorization:'Bearer '+accounts.USER.token,'Last-Event-ID':String(from)},signal:ac.signal});
 if(r.status!==200||!r.headers.get('content-type')?.includes('text/event-stream'))return {http:r.status,frames};
 const reader=r.body.getReader(),dec=new TextDecoder('utf-8',{fatal:true});let buf='';
 while(frames.length<want){const {done,value}=await reader.read();if(done)break;buf+=dec.decode(value,{stream:true}).replaceAll('\r','');let i;
 while((i=buf.indexOf('\n\n'))>=0){const raw=buf.slice(0,i);buf=buf.slice(i+2);const lines=raw.split('\n');const id=lines.find(x=>x.startsWith('id:'));if(!id)continue;const data=lines.filter(x=>x.startsWith('data:')).map(x=>x.slice(5).trimStart()).join('\n');frames.push({id:Number(id.slice(3)),type:lines.find(x=>x.startsWith('event:'))?.slice(6).trim(),data:JSON.parse(data)});if(frames.length===want)break;}
 }return {http:r.status,frames};
 }finally{clearTimeout(timer);ac.abort();}
}
const first=await stream(0,1),tail=await stream(cursor,jsonEvents.length-1);
const frames=[...first.frames,...tail.frames];
const matches=frames.every((v,i)=>v.id===jsonEvents[i]?.seq&&v.type===jsonEvents[i]?.type&&JSON.stringify(v.data)===JSON.stringify(jsonEvents[i]?.data));
ck('FT-SES-02 SSE and resume',first.http===200&&tail.http===200&&frames.length===jsonEvents.length&&matches&&frames.some(f=>f.type==='assistant/message')&&frames.some(f=>f.type==='turn/end'&&f.data.status==='SUCCEEDED'),{http:[first.http,tail.http],frameIds:frames.map(f=>f.id),types:frames.map(f=>f.type)});
const has=x=>typeof x==='string'?x.includes(marker):Array.isArray(x)?x.some(has):!!x&&typeof x==='object'&&Object.values(x).some(has);
ck('FT-SES-05 strict UTF-8 frames',frames.some(f=>f.type==='assistant/message'&&has(f.data)),{expectedUtf8Hex:Buffer.from(marker).toString('hex')});
const userDiag=await api('USER','GET',path+'/events?surfaceOnly=false');
ck('FT-SES-04 USER denial envelope',userDiag.status===403&&userDiag.code==='SESSION_DIAGNOSTIC_VIEW_FORBIDDEN');

NODE
