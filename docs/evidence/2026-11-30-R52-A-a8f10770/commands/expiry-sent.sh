set -eu
cd /home/agent-platform/r22-candidates/cand-20261130-a8f10770/r52-current
prefix=agent-platform-s4-a8f10770
test "$(docker exec "$prefix-pg" psql -XAt -U agentplat -d s4_e2e -c "select count(*) from engine.chat_turn_state where status in ('PENDING','RUNNING')")" = 0
test ! -e p18990.r52-original
mv p18990.sock p18990.r52-original
cleanup_fault() {
 if [ -n "${fault_pid:-}" ]; then kill "$fault_pid" 2>/dev/null || true; wait "$fault_pid" 2>/dev/null || true; fi
 if [ -S p18990.sock ]; then unlink p18990.sock; fi
 mv p18990.r52-original p18990.sock
}
trap cleanup_fault EXIT
python3 -u - <<'PY' > r52-response-count.txt 2>&1 &
import socketserver,socket,http.client,time
from http.server import BaseHTTPRequestHandler
class Fault(BaseHTTPRequestHandler):
 def do_POST(self):
  raw=self.rfile.read(int(self.headers.get('Content-Length','0')))
  if self.path.split('?')[0].endswith('/chat/completions'):
   print('controlled completion 503',flush=True)
   time.sleep(19)
   try:
    self.send_response(503);self.send_header('Content-Length','0');self.end_headers()
   except OSError: pass
  else:
   conn=http.client.HTTPConnection('127.0.0.1',18990,timeout=12)
   try:
    conn.request('POST',self.path,raw,dict(self.headers))
    res=conn.getresponse();data=res.read()
    self.send_response(res.status);self.send_header('Content-Type',res.getheader('Content-Type','application/json'));self.send_header('Content-Length',str(len(data)));self.end_headers();self.wfile.write(data)
   finally:conn.close()
 def log_message(self,*args): pass
class Server(socketserver.ThreadingMixIn,socketserver.UnixStreamServer):daemon_threads=True
Server('p18990.sock',Fault).serve_forever()
PY
fault_pid=$!
for i in $(seq 1 50); do [ -S p18990.sock ] && break; sleep .1; done
test -S p18990.sock
docker run --rm -i --network "container:$prefix-pg" -v "$PWD:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE' > r52-expiry-sent.json
import fs from 'node:fs';import crypto from 'node:crypto';import {setTimeout as sleep} from 'node:timers/promises';
const ids=JSON.parse(fs.readFileSync('identities.json','utf8')),host='http://127.0.0.1:18090',sessions='/v1/apps/r22e2-real-v2/sessions';
async function http(role,method,path,body){
const res=await fetch(host+path,{method,headers:{Authorization:'Bearer '+ids[role].token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(25000)});
const x=await res.json().catch(()=>({}));return {http:res.status,code:x.code,trace:x.traceId,data:x.data};}
const create=await http('USER','POST',sessions,{}); if(create.http!==200)throw Error('create '+create.http+' '+create.code);
const sid=create.data.sessionId;
const t=await http('USER','POST',sessions+'/'+sid+'/turns',{requestId:crypto.randomUUID(),inputs:{message:'Reply OK.'}});
if(t.http!==200||!t.data?.runId)throw Error('turn '+t.http+' '+t.code);
console.log(JSON.stringify({sid,run:t.data.runId,http:t.http,trace:t.trace}));
NODE
cat r52-expiry-sent.json
for i in $(seq 1 100); do grep -q 'controlled completion 503' r52-response-count.txt && break; sleep .2; done
grep -q 'controlled completion 503' r52-response-count.txt
test "$(docker inspect -f '{{index .Config.Labels "agent-platform.s4-owner"}}' "$prefix-engine")" != ""
rid=$(python3 -c 'import json;print(json.load(open("r52-expiry-sent.json"))["run"])')
test "$(docker exec "$prefix-pg" psql -XAt -U agentplat -d s4_e2e -c "select count(*) from engine.model_invocation m join engine.run r on r.id=m.run_id where r.public_id='$rid' and m.status='DISPATCHED' and m.sdk_attempts=1")" = 1
docker pause "$prefix-engine" >/dev/null
trap 'docker unpause "$prefix-engine" >/dev/null 2>&1 || true; cleanup_fault' EXIT
sleep 65
docker unpause "$prefix-engine" >/dev/null
cleanup_fault
trap - EXIT
docker run --rm -i --network "container:$prefix-pg" -v "$PWD:/result:ro" -w /result node:22-bookworm-slim node --input-type=module <<'NODE'
import fs from 'node:fs';import crypto from 'node:crypto';import {setTimeout as sleep} from 'node:timers/promises';
const ids=JSON.parse(fs.readFileSync('identities.json','utf8')),host='http://127.0.0.1:18090',sessions='/v1/apps/r22e2-real-v2/sessions';
async function http(role,method,path,body){
const res=await fetch(host+path,{method,headers:{Authorization:'Bearer '+ids[role].token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(25000)});
const x=await res.json().catch(()=>({}));return {http:res.status,code:x.code,trace:x.traceId,data:x.data};}
const receipt=JSON.parse(fs.readFileSync('r52-expiry-sent'+'.json','utf8')), p=sessions+'/'+receipt.sid;
let tail;
for(let i=0;i<55;i++){let e=await http('USER','GET',p+'/events?afterSeq=0'); if(e.http!==200)throw Error(e.http+' '+e.code);
const es=e.data.events;tail=es.find(z=>z.type==='turn/end');
if(tail){console.log(JSON.stringify({sid:receipt.sid,run:receipt.run,events:es.map(z=>[z.seq,z.type,z.data?.status,z.data?.reason,z.data?.semantic]),trace:e.trace}));break;}
await sleep(1400);}
if(tail?.data?.status!=='FAILED')throw Error('failed terminal missing');
const t=await http('USER','POST',p+'/turns',{requestId:crypto.randomUUID(),inputs:{message:'Please reply with just OK.'}});
console.log(JSON.stringify({sameSession:receipt.sid,nextRun:t.data?.runId,http:t.http,code:t.code,trace:t.trace}));if(t.http!==200||!t.data?.runId)throw Error('same session rejected');

NODE
docker exec -i "$prefix-pg" psql -XAt -v ON_ERROR_STOP=1 -U agentplat -d s4_e2e -v sid="$(python3 -c 'import json;print(json.load(open("r52-expiry-sent.json"))["sid"])')" <<'SQL'
select t.turn_no,r.public_id,r.status,r.stop_reason,v.status,t.interruption_reason,a.blocked_reason,
(select count(*) from model.call_log m where m.run_id=r.public_id), (select string_agg(m.status||'/'||coalesce(m.error_code,''),',') from model.call_log m where m.run_id=r.public_id),
(select count(*) from engine.session_event e where e.session_id=t.session_id and e.type='turn/end' and e.data->>'turn'=t.turn_no::text)
from engine.chat_turn t join engine.chat_turn_state v using(session_id,turn_no) join engine.run r on r.public_id=t.run_public_id join engine.run_authority a on a.run_id=r.id where t.session_id=:'sid' order by t.turn_no;
SQL
