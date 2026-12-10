import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";

// 仅用于本机 dev-hmac fixture。凭据不写入证据。只清理本次成功创建的随机草稿。
const secret = process.env.AGENT_JWT_SECRET;
assert(secret && process.env.V02_LOCAL_FIXTURE === "1");
const base = "http://127.0.0.1:18080";
const app = "v02-check-" + crypto.randomUUID().slice(0, 8);
const path = "/admin/apps/" + app;
const records = [];
const admin = ["ADMIN"];
function token(roles) {
  const now = Math.floor(Date.now() / 1000);
  const encode = data => Buffer.from(JSON.stringify(data)).toString("base64url");
  const body = encode({alg:"HS256", typ:"JWT"}) + "." + encode({
    iss:"agent-platform-v12", aud:"agent-platform", token_use:"user",
    sub:"v02-" + roles.join("-").toLowerCase(), tenant_id:"local-v12",
    roles, attributes:{region:["LOCAL"]}, iat:now, exp:now+300, jti:crypto.randomUUID()
  });
  return body + "." + crypto.createHmac("sha256",secret).update(body).digest("base64url");
}
async function call(label, method, route, body, roles=admin, expected=200) {
  const r = await fetch(base+route, {method, redirect:"error", signal:AbortSignal.timeout(30000),
    headers:{Authorization:"Bearer "+token(roles),"Content-Type":"application/json"},
    body:JSON.stringify(body)});
  const {code,data,traceId,message} = await r.json();
  const row = {label,roles,http:r.status,code,traceId,runId:data?.runId,status:data?.status};
  records.push(row);
  console.log(row);
  assert.equal(r.status,expected,message);
  if(expected===200) assert.equal(code,"OK");
  if(expected===403) assert.equal(code,"SYS-APP-4031");
  if(expected===400) assert.equal(code,"INVALID_GUARD");
  return data;
}
const providers = await call("check local fixture","GET","/admin/model-providers");
const entries = await call("read fixture binding","GET","/admin/model-entries");
const fixture = providers.find(p => p.name === "U01 slow fixture model");
assert(fixture && /^http:\/\/(127\.0\.0\.1|localhost)(:|\/)/.test(fixture.baseUrl));
const entry = entries.find(e => e.providerId === fixture.id && e.modelName === "gpt-4-u12");
assert(entry);
let draft = await call("create disposable draft","POST","/admin/apps",{code:app,name:"角色匹配验证",type:"CHAT"});
try {
  for (const mode of ["INVALID",undefined,"all","any"]) {
    const guard = {roles:["BUILDER","OPERATOR"],rolesMode:mode,attributes:{}};
    const config = {guard,modelBinding:{modelEntryId:entry.id},promptSource:"DIRECT",
      systemPrompt:"请只回答验证成功",skillRefs:[],requiredLabels:["LOCAL"]};
    const label = mode ?? "omitted";
    const result = await call("save "+label,"PUT",path+"/config",{draftRev:draft.draftRev,config},admin,mode==="INVALID"?400:200);
    if(mode==="INVALID") continue;
    draft = result;
    const saved = await call("read "+label,"GET",path);
    assert.deepEqual(saved.config.guard,JSON.parse(JSON.stringify(guard)));
    for (const [extra,allowed] of [[[],false],[["OPERATOR"],mode==="any"],[["BUILDER"],mode==="any"],[["BUILDER","OPERATOR"],true],[["ADMIN"],true]]) {
      const roles = ["EDITOR",...extra];
      const run = await call(label,"POST","/admin/debug-runs",{appCode:app,mode:"FULL",inputs:{message:"验证角色"},requestId:crypto.randomUUID()},roles,allowed?200:403);
      if (!allowed) continue;
      assert(run.runId);
      for(let i=0;i<40;i++) {
        await new Promise(resolve=>setTimeout(resolve,500));
        const status=await call("poll "+label,"GET","/admin/debug-runs/"+run.runId+"/status",undefined,roles);
        if(status.status==="SUCCEEDED") break;
        assert(!["FAILED","CANCELLED"].includes(status.status) && i<39,"调试未成功");
      }
    }
  }
} finally {
  await call("delete own unpublished draft","DELETE",path);
}
fs.writeFileSync(new URL("live.json",import.meta.url),JSON.stringify({app,records},null,2)+"\n");
