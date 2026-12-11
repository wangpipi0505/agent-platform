import assert from "node:assert/strict";
import { mkdir,writeFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { resolve } from "node:path";
import { createServer } from "vite";
import vue from "@vitejs/plugin-vue";
import { chromium, expect } from "@playwright/test";

const root=fileURLToPath(new URL("../",import.meta.url));
const channel=process.env.TEST_BROWSER || "chrome", evidence=resolve(root,"../docs/evidence/Assistant-vNext/history-query",channel);
const app="history_fixture",session="s_"+"a".repeat(32);
const run = i => "r_"+String(i).repeat(32);
const questions=["查询场景总数","提交测试请求","未取得授权的旧问题"];
const replies=["共有 3 项","请核对原记录","已有历史结果"];
const turns=questions.map((_,i)=>({turn_no:i+1,run_public_id:run(i+1)}));
const events=[];
function add(type,data){events.push({seq:events.length+1,type,data});}
questions.forEach((q,i)=>{
  add("turn/start",{turn:i+1});add("user/message",{content:{message:q}});
  add("tool/call",{name:"fixture",callId:String(i+1)});
  add("tool/result",{callId:String(i+1),meta:{status:"SUCCEEDED",...(i<2?{isMock:i===1}:{})}});
  add("assistant/message",{content:replies[i],runId:run(i+1)});add("turn/end",{turn:i+1,status:"SUCCEEDED",reason:"completed"});
});
const snapshot={sessionId:session,appCode:app,versionNo:1,eventWatermark:events.length,turns,
  messages:events.filter(e=>e.type.endsWith("/message")).map(e=>({seq:e.seq,role:e.type.split("/")[0],content:e.data}))};
await mkdir(evidence,{recursive:true});
const server=await createServer({root,configFile:false,plugins:[vue()],define:{"import.meta.env.VITE_BUILD_ASSISTANT_APP_CODE":JSON.stringify(app)},
  cacheDir:resolve(root,"node_modules/.vite-history-query"),server:{host:"127.0.0.1",port:0,hmr:false},logLevel:"error"});
await server.listen();
const browser=await chromium.launch({channel});
const results=[];
try {
 for(const client of ["sdk","admin","standalone"]){
  const page=await browser.newPage({viewport:{width:1250,height:865}});
  const posts=[],errors=[],liveEvents=[...events];
  let releaseStream;
  const fresh=new Promise(resolve=>{releaseStream=resolve;});
  const freshReply="本次重新查询得到 4 项";
  page.on("pageerror",e=>errors.push(e.message));
  page.setDefaultTimeout(10000);
  await page.exposeFunction("desktopIdentity",()=>({accessToken:"fixture",user:{tenantId:"fixture",principalId:"editor",roles:["ADMIN"]}}));
  await page.route(url=>url.pathname.startsWith("/v1/")||url.pathname.startsWith("/admin/runs/")||url.pathname==="/admin/skills",async route=>{
    const path=new URL(route.request().url()).pathname;
    let data={},status=200;
    if (route.request().method()==="POST" && path.endsWith("/turns")){
      posts.push(route.request().postDataJSON());
      // Model a permission change at admission. A failed requery must never revert to an ordinary send.
      if(posts.length===1) status=403;
      else {
        data={runId:run(4),status:"SUCCEEDED"};
        for(const [type,eventData] of [["turn/start",{turn:4}],["user/message",{content:{message:questions[0]}}],
          ["assistant/message",{runId:run(4),content:freshReply}],["turn/end",{turn:4,status:"SUCCEEDED",reason:"completed"}]])
          liveEvents.push({type,data:eventData,seq:liveEvents.length+1});
        releaseStream();
      }
    } else if(path==="/v1/apps/"+app+"/sessions")data={sessions:[{sessionId:session,title:"会话夹具"}]};
    else if(path.endsWith("/sessions/"+session))data=snapshot;
    else if(path.endsWith("/events/stream")) {
      await fresh;
      const mark=Number(route.request().headers()["last-event-id"]) || 0;
      await route.fulfill({status:200,contentType:"text/event-stream",body:liveEvents.filter(e=>e.seq>mark)
        .map(e=>`id: ${e.seq}\nevent: ${e.type}\ndata: ${JSON.stringify(e.data)}\n\n`).join("") || ":keepalive\n\n"}).catch(()=>{});return;
    } else if(path.includes("/sessions/")&&path.endsWith("/events")) {
      const after=Number(new URL(route.request().url()).searchParams.get("afterSeq") || 0);
      data={events:liveEvents.filter(e=>e.seq>after),nextAfterSeq:liveEvents.length,truncated:false};
    } else if(path.endsWith("/input-schema")) data={appCode:app,name:"夹具",type:"CHAT",versionNo:1,inputSchema:{type:"object",properties:{message:{type:"string"}}}};
    else if(path.endsWith("/"+run(4)+"/events")) {
      await route.fulfill({status:200,contentType:"text/event-stream",body:"id: 1\nevent: RUN_FINISHED\ndata: {\"status\":\"SUCCEEDED\"}\n\n"});return;
    } else if(path.endsWith("/"+run(4))) {
      data={runId:run(4),status:"SUCCEEDED",eventsWatermark:1,output:{text:freshReply},events:[{seq:1,type:"RUN_FINISHED",payload:{status:"SUCCEEDED"}}]};
    } else if(path.includes("/runs/") && !path.endsWith("/semantic-results")){
      const id=path.split("/").at(-1),i=[run(1),run(2),run(3)].indexOf(id);
      data={runId:id,status:"SUCCEEDED",eventsWatermark:4,inputs:{message:questions[i]},output:{text:replies[i]},
        toolReceipts:[{status:"SUCCEEDED",...(i<2?{isMock:i===1}:{})}],
        ...(i===0?{readOnlyReplay:{sessionId:session,runId:id}}:{}),
        ...(i===2?{readOnlyReplay:{sessionId:"s_"+"b".repeat(32),runId:id}}:{})};
    } else if(path.endsWith("/usage"))data={calls:0,turns:3};
    else if(path==="/admin/skills")data=[];
    await route.fulfill({status,contentType:"application/json",body:JSON.stringify({code:status===200?"OK":"READ_ONLY_REPLAY_UNAVAILABLE",data,message:"当前无法确认授权"})});
  });
  await page.goto(server.resolvedUrls.local[0]+"tests/assistant-desktop.html?"+new URLSearchParams({client,session}));
  if(client!=="standalone"){
    await page.locator(client==="sdk"?"#host":"[data-testid=build-assistant-entry]").click();
    const panel=page.locator(client==="sdk"?".drawer":".assistant-panel");
    await panel.locator("header nav button").nth(1).click();
    await panel.getByRole("button",{name:"会话夹具",exact:true}).click();
  }
  const edit=page.getByRole("button",{name:"编辑提问",exact:true}), repeat=page.getByRole("button",{name:"重新查询",exact:true});
  const input=page.locator(client==="sdk"?".composer textarea":client==="admin"?".assistant-input textarea":".conversation-composer textarea");
  await expect(edit).toHaveCount(3);
  await expect(repeat).toHaveCount(1);
  const sources=page.locator(client==="sdk"?".tool-receipt":client==="admin"?".assistant-tools":"details.message-sources");
  await expect(sources).toHaveCount(3);
  for (const [i,label] of ["已返回结果","模拟结果","来源待核对"].entries()) {
    await sources.nth(i).locator("summary").click();
    await expect(sources.nth(i)).toContainText(label);
  }
  await edit.nth(1).click();
  await expect(input).toHaveValue(questions[1]);
  assert.equal(posts.length,0);
  await input.fill("需要保留的草稿");
  await repeat.click();
  await expect.poll(()=>posts.length).toBe(1);
  assert.equal(posts[0].readOnlyReplayOf,run(1));
  assert.equal(posts[0].inputs.message,questions[0]);
  assert.ok(posts[0].requestId);
  await expect(input).toHaveValue("需要保留的草稿");
  await expect(page.getByText(replies[1],{exact:true}).first()).toBeVisible();
  await repeat.click();
  await expect.poll(()=>posts.length).toBe(2);
  assert.equal(posts[1].requestId,posts[0].requestId);
  assert.equal(posts[1].readOnlyReplayOf,run(1));
  await expect(page.getByText(freshReply,{exact:true}).first()).toBeVisible();
  await expect(page.getByText(replies[0],{exact:true}).first()).toBeVisible();
  await expect(input).toHaveValue("需要保留的草稿");
  assert.deepEqual(errors,[]);
  results.push({client,editWithoutPost:true,safeRequeryActions:1,draftRetained:true,immutableReply:true,newReply:freshReply,
    receiptLabels:["已返回结果","模拟结果","来源待核对"],
    posts:posts.map(p=>({requestId:p.requestId,readOnlyReplayOf:p.readOnlyReplayOf})),admission:[403,200]});
  await page.screenshot({path:resolve(evidence,client+".png")});
  await page.close();
 }
 await writeFile(resolve(evidence,"result.json"),JSON.stringify({channel,version:browser.version(),results},null,2)+"\n");
 console.log(JSON.stringify({channel,results}));
}finally{await browser.close();await server.close();}
