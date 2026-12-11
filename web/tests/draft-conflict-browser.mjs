import { chromium, expect } from "@playwright/test";
import assert from "node:assert/strict";
import { createServer } from "vite";
import vue from "@vitejs/plugin-vue";
import { mkdir, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

const web = fileURLToPath(new URL("../", import.meta.url));
const evidence = resolve(web, "../docs/evidence/Assistant-vNext/workspace-conflicts", process.env.TEST_BROWSER || "chrome");
await mkdir(evidence, {recursive:true});
const server = await createServer({configFile:false, root:resolve(web,"admin"), plugins:[vue()],
  define:{"import.meta.env.VITE_AUTH_MODE":JSON.stringify("dev"),"import.meta.env.VITE_MOCK":"false"},
  cacheDir:resolve(web,"node_modules/.vite-conflict-test"), logLevel:"error",
  server:{host:"127.0.0.1",port:0,hmr:false,fs:{allow:[web]},proxy:{}}});
await server.listen();
const base = server.resolvedUrls.local[0];
const browser = await chromium.launch({channel:process.env.TEST_BROWSER || "chrome",headless:true});
const copy = structuredClone;
let detail = {code:"conflict-fixture",name:"测试助手",description:"基线说明",domain:"原领域",bizCategory:"GENERAL",tags:[],
  type:"CHAT",status:"DRAFT",currentVersionNo:1,draftRev:1,updatedAt:"2026-12-11T00:00:00Z",
  config:{systemPrompt:"旧提示",modelBinding:{modelEntryId:1},guard:{roles:["USER"],attributes:{}},skillRefs:[],promptRefs:[],requiredLabels:[]}};
const published = copy(detail);
let manifest = {metadata:{name:"测试清单"},model:{defaultBinding:{providerCode:"fixture",modelName:"初始模型"}},
  skills:{guideRefs:["guide@1"],toolGrants:[]},contextPolicy:{maxTurns:12,contextBudget:1000,compactionThreshold:0.8,historyWindow:5},permission:{roles:["USER"]}};
let revision = 1;
const requests = [], observations = [], errors = [];
const apiRoot = "/admin/apps/conflict-fixture";
try {
  const context = await browser.newContext({viewport:{width:1180,height:850}});
  await context.route(url => ["/admin/","/auth/","/v1/"].some(p=>url.pathname.startsWith(p)) && url.origin === new URL(base).origin, async route => {
    const method = route.request().method(), url = new URL(route.request().url()), path = url.pathname;
    const input = method === "PUT" ? route.request().postDataJSON() : undefined;
    let data = [], status = 200, code = "OK", message = "";
    if (path === "/auth/dev-token") data = {accessToken:"isolated-fixture",expiresIn:600,user:{tenantId:"fixture",principalId:"editor",roles:["ADMIN"]}};
    else if (path === apiRoot+"/manifest") {
      if (method === "PUT") {
        if (input.baseRevision !== revision) {status=409;code="MANIFEST_REVISION_CONFLICT";}
        else {revision++;manifest=copy(input.manifest);}
      }
      data = {manifest:copy(manifest),revision,digest:"digest-"+revision,createdAt:new Date().toISOString(),validation:{ok:true,issues:[]}};
    } else if (path === apiRoot || path === apiRoot+"/config" || path === "/admin/flows/conflict-fixture") {
      if (method === "PUT") {
        if (input.draftRev !== detail.draftRev || (input.expectedLayout && JSON.stringify(input.expectedLayout) !== JSON.stringify(detail.layout))) {status=409;code="DRAFT_CONFLICT";}
        else detail = {...detail,...copy(input),draftRev:detail.draftRev+1,updatedAt:new Date().toISOString()};
      }
      data = copy(detail);
    } else if (path === apiRoot+"/versions") data=[{versionNo:1}];
    else if (path === apiRoot+"/versions/1") data={...published,versionNo:1};
    else if (path === apiRoot+"/publish/precheck") {
      data={draftRev:detail.draftRev,precheckId:"test-check",passed:false,report:{checks:[]},candidateSha256:"fixture-hash"};
    }
    requests.push({method,path,revision:input?.baseRevision ?? input?.draftRev,status,code});
    return route.fulfill({status,json:{code,message:message||code,data}});
  });
  async function open() {
    const page = await context.newPage();
    page.on("pageerror",e=>errors.push(e.message));
    await page.goto(base+"#/apps/conflict-fixture");
    await page.getByRole("button",{name:"进入开发工作台"}).click();
    await page.getByRole("heading",{name:"装配清单（manifest）"}).waitFor();
    return page;
  }
  const mine = await open(), other = await open();
  const button = (page,label) => page.getByRole("button",{name:label,exact:true});
  const model = page => page.locator('[data-partition="model"] input[placeholder="模型条目名称"]');
  const writing = () => requests.filter(r=>r.method==="PUT").length;
  const panel = mine.getByRole("region",{name:"草稿冲突比较"});
  const select = path => panel.getByRole("combobox",{name:path+" 保留值",exact:true});
  const text = async (p) => p.locator('[data-path="/model/defaultBinding/modelName"] dd').allTextContents();
  const selectMine = async path => {await select(path).selectOption("local");await button(panel,"应用选择到草稿").click();};
  await model(mine).fill("本地模型"); await model(other).fill("同事模型一");
  await button(other,"保存 manifest").click();
  await expect(other.getByText(/manifest 已保存为修订 2/)).toBeVisible();
  await button(mine,"保存 manifest").click();
  await expect(panel).toBeVisible(); assert.deepEqual(await text(panel),["初始模型","本地模型","同事模型一"]);
  await expect(button(panel,"应用选择到草稿")).toBeDisabled();
  await button(panel,"返回本地编辑").click(); await expect(model(mine)).toHaveValue("本地模型");
  await button(mine,"保存 manifest").click(); await selectMine("/model/defaultBinding/modelName");
  await model(other).fill("同事模型二"); await button(other,"保存 manifest").click();
  await expect(other.getByText(/manifest 已保存为修订 3/)).toBeVisible();
  await button(mine,"保存 manifest").click(); await expect(panel).toBeVisible();
  assert.deepEqual(await text(panel),["同事模型一","本地模型","同事模型二"]);
  assert.equal(manifest.model.defaultBinding.modelName,"同事模型二");
  await expect(button(panel,"应用选择到草稿")).toBeDisabled();
  await panel.screenshot({path:resolve(evidence,"manifest-second-conflict.png")});
  const beforeChoice = writing();
  await selectMine("/model/defaultBinding/modelName");assert.equal(writing(),beforeChoice);
  await button(mine,"保存 manifest").click();
  await expect.poll(()=>requests.filter(r=>r.path.endsWith("/publish/precheck")).length).toBe(1);
  assert.equal(manifest.model.defaultBinding.modelName,"本地模型");
  observations.push({case:"清单两次并发",base:[1,2,3],finalRevision:revision,explicitSensitiveChoice:true,prechecks:1});

  const metadata = page => page.getByRole("button",{name:/编辑智能体名称与分类/});
  async function editDescription(page,value) {
    const field = page.locator(".el-form-item").filter({has:page.locator("label").filter({hasText:/^说明$/})}).locator("textarea");
    if (!await field.isVisible()) await metadata(page).click();
    await field.fill(value);return field;
  }
  const field = await editDescription(mine,"本人说明");
  await editDescription(other,"同事说明");await button(other,"保存应用信息").click();
  await expect.poll(()=>detail.description).toBe("同事说明");
  await button(mine,"保存应用信息").click();
  await expect(panel).toBeVisible();
  assert.deepEqual(await panel.locator('[data-path="/description"] dd').allTextContents(),["基线说明","本人说明","同事说明"]);
  await selectMine("/description");
  assert.equal(detail.description,"同事说明");
  const chatNav = mine.getByRole("navigation",{name:"工作区锚点"}).getByRole("link",{name:"编排",exact:true});
  await chatNav.click();await button(mine,"取消").click();
  await expect(field).toHaveValue("本人说明");
  await chatNav.click();await button(mine,"保存并离开").click();
  await expect.poll(()=>detail.description).toBe("本人说明");
  const prompt = mine.getByRole("textbox",{name:"系统提示词"});
  await prompt.waitFor();await prompt.fill("本人提示");
  // A separate HTTP writer advances only the test fixture.
  const update = async (part) => other.evaluate(async ({path,patch})=>{
    const get = async (path) => (await fetch(path)).json();
    const head = (await get(path)).data;
    const response = await fetch(path+"/config",{method:"PUT",headers:{"Content-Type":"application/json"},body:JSON.stringify({draftRev:head.draftRev,config:{...head.config,...patch}})});
    if (!response.ok) throw Error("测试并发写入失败");
  },{path:apiRoot,patch:part});
  await update({systemPrompt:"他人提示",guard:{roles:["BUILDER"],attributes:{}}});
  await button(mine,"保存草稿").click();await expect(panel).toBeVisible();
  await select("/systemPrompt").selectOption("local");await expect(button(panel,"应用选择到草稿")).toBeDisabled();
  await select("/guard/roles").selectOption("remote");await button(panel,"应用选择到草稿").click();
  await expect(prompt).toHaveValue("本人提示");
  await button(mine,"保存草稿").click();
  await expect.poll(()=>detail.config.systemPrompt).toBe("本人提示");
  assert.deepEqual(detail.config.guard.roles,["BUILDER"]);
  await expect.poll(()=>requests.filter(r=>r.path.endsWith("/publish/precheck")).length).toBe(2);
  await prompt.fill("放弃这个改动");
  await mine.getByRole("navigation",{name:"工作区锚点"}).getByRole("link",{name:"概览"}).click();
  await button(mine,"放弃并离开").click();await expect(metadata(mine)).toBeVisible();
  assert.equal(detail.config.systemPrompt,"本人提示");
  const edited = await editDescription(mine,"历史对照中的未保存值");
  const writesBeforeRestore = writing();
  await button(mine,"试用当前草稿").click();
  await button(mine,"试用上次保存版").click();
  const trial = mine.getByRole("dialog",{name:"试用已保存草稿"});
  await expect(trial).toBeVisible();
  await mine.keyboard.press("Escape");
  await expect(trial).toBeHidden();
  await expect(edited).toHaveValue("历史对照中的未保存值");
  assert.equal(writing(),writesBeforeRestore);
  await button(mine,"比较与恢复").click();
  const drawer = mine.getByRole("dialog",{name:"比较与恢复"});
  await drawer.getByRole("combobox",{name:"比较来源"}).selectOption("1");
  const restoredField = drawer.locator(".difference").filter({has:mine.getByRole("checkbox",{name:"/description",exact:true})});
  await expect(restoredField).toContainText("基线说明");
  await expect(restoredField).toContainText("历史对照中的未保存值");
  await restoredField.getByRole("checkbox").check();
  await button(drawer,"恢复所选字段到草稿").click();
  await expect(edited).toHaveValue("基线说明");
  assert.equal(writing(),writesBeforeRestore);
  assert.equal(detail.description,"本人说明");
  observations.push({case:"历史字段恢复",version:1,restored:"/description",serverUntouched:true});
  detail = {...detail,type:"FLOW",definition:{definitionVersion:"1.0",trigger:"TASK",entry:"start",inputs:[],outputs:[],joins:[],
    executionRules:{parallel:false,maxParallel:1,cyclesForbidden:true},
    nodes:[{id:"start",type:"START",name:"开始步骤"},{id:"end",type:"END",name:"结束步骤"}],edges:[{from:"start",to:"end"}]},
    layout:{start:{x:80,y:100},end:{x:400,y:100}}};
  const flowPage = await open();
  await flowPage.getByRole("navigation",{name:"工作区锚点"}).getByRole("link",{name:"编排",exact:true}).click();
  const node = flowPage.locator('.x6-node[data-cell-id="start"]');
  await node.click({force:true});
  const nodeName = flowPage.getByPlaceholder("填写便于识别的名称");
  await nodeName.fill("本人步骤");
  detail.layout.start.x = 200;
  await button(flowPage,"保存编排").click();
  const flowPanel = flowPage.getByRole("region",{name:"草稿冲突比较"});
  await expect(flowPanel).toBeVisible();
  await expect(flowPanel.locator('[data-path="/layout/start/x"]')).toContainText("200");
  for (const picker of await flowPanel.getByRole("combobox").all()) {
    await picker.selectOption((await picker.getAttribute("aria-label")).startsWith("/definition/") ? "local" : "remote");
  }
  await button(flowPanel,"应用选择到草稿").click();
  await button(flowPage,"保存编排").click();
  await expect.poll(()=>detail.definition.nodes[0].name).toBe("本人步骤");
  assert.equal(detail.layout.start.x,200);
  observations.push({case:"画布布局按独立基线比较",remoteX:200,nodeName:detail.definition.nodes[0].name});
  assert.equal(requests.filter(r=>r.path.endsWith("/publish/commit")).length,0);
  assert.deepEqual(errors,[]);
  observations.push({case:"基本信息与对话配置",localPrompt:detail.config.systemPrompt,remoteRoles:detail.config.guard.roles,leave:["取消","保存并离开","放弃并离开"]});
  observations.push({case:"试用上次保存版",unsavedInputPreserved:true,startedRuns:requests.filter(r=>r.path==="/admin/debug-runs"&&r.method==="POST").length});
  assert.equal(observations.at(-1).startedRuns,0);
  const record = {channel:process.env.TEST_BROWSER || "chrome",browser:browser.version(),fixture:"loopback HTTP, memory-only test copy",observations,requests:requests.filter(r=>r.method==="PUT"||r.path.endsWith("/publish/precheck")),errors};
  await writeFile(resolve(evidence,"dom-results.json"),JSON.stringify(record,null,2)+"\n");
  console.log(JSON.stringify(observations));
} finally {
  await browser.close();await server.close();
}
