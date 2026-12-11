import { chromium, expect } from "@playwright/test";
import { createServer } from "vite";
import vue from "@vitejs/plugin-vue";
import { readFile, mkdir, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import assert from "node:assert/strict";

const fixture = process.env.VERSION_IMPACT_BROWSER_FIXTURE;
if (!fixture) throw new Error("VERSION_IMPACT_BROWSER_FIXTURE must point to the response from VersionImpactPostgresTest");
const impact = JSON.parse(await readFile(fixture, "utf8"));
const app = impact.data.appCode, apiRoot = "/admin/apps/"+app;
const web = fileURLToPath(new URL("../", import.meta.url));
const evidence = resolve(web, "../docs/evidence/Assistant-vNext/closure-versions/impact");
await mkdir(evidence,{recursive:true});
const server = await createServer({configFile:false,root:resolve(web,"admin"),plugins:[vue()],
  define:{"import.meta.env.VITE_AUTH_MODE":JSON.stringify("dev"),"import.meta.env.VITE_MOCK":"false"},
  cacheDir:resolve(web,"node_modules/.vite-impact-test"),logLevel:"error",
  server:{host:"127.0.0.1",port:0,hmr:false,fs:{allow:[web]},proxy:{}}});
await server.listen();
const base = server.resolvedUrls.local[0];
let browser;
try {
  browser = await chromium.launch({channel:process.env.TEST_BROWSER||"chrome",headless:true});
  const page = await browser.newPage({viewport:{width:1440,height:980}});
  const errors=[], observations=[];
  page.on("pageerror",e=>errors.push(e.message));
  let impactStatus=200, impactReads=0, rollbacks=0;
  await page.route(url=>url.origin===new URL(base).origin && ["/admin/","/auth/","/v1/"].some(p=>url.pathname.startsWith(p)),async route=>{
    const path = new URL(route.request().url()).pathname;
    let data=[];
    if(path === apiRoot+"/version-impact"){
      impactReads++;
      return route.fulfill({status:impactStatus,json:impactStatus===200?impact:{code:"UNAVAILABLE",message:"不可读取",data:null}});
    }
    if(path==="/auth/dev-token") data={accessToken:"fixture",expiresIn:600,user:{tenantId:"fixture",principalId:"editor",roles:["ADMIN"]}};
    if(path===apiRoot) data={code:app,name:"影响核对",type:"CHAT",status:"PUBLISHED",currentVersionNo:2,draftRev:1,
      config:{guard:{roles:["USER"],attributes:{}},skillRefs:[],promptRefs:[],requiredLabels:[]},tags:[]};
    if(path===apiRoot+"/versions") data=[1,2,3,4].map(versionNo=>({versionNo}));
    if(path===apiRoot+"/rollback") rollbacks++;
    await route.fulfill({status:200,json:{code:"OK",message:"",data}});
  });
  async function open() {
    await page.goto(base+"#/apps/"+app);
    await page.getByRole("button",{name:"进入开发工作台"}).click();
    await expect(page.getByRole("heading",{name:"版本记录"})).toBeVisible();
  }
  await open();
  const row = n => page.locator("tr.el-table__row").filter({has:page.getByRole("cell",{name:String(n),exact:true})})
      .filter({has:page.getByRole("button",{name:"恢复为草稿"})});
  await expect(row(2)).toContainText("2 / 2");
  await expect(row(1)).toContainText("0 / 0");
  await expect(row(3)).toContainText("0 / 未知");
  await expect(row(4)).toContainText("未知 / 未知");
  await row(1).scrollIntoViewIfNeeded();
  await page.screenshot({path:resolve(evidence,"version-table.png")});
  const reads=impactReads;
  await row(1).getByRole("button",{name:"切换至此版"}).click();
  const dialog=page.getByRole("dialog",{name:"切换在线版本"});
  await expect(dialog).toContainText("v2 进行中会话 2，待写操作 2");
  await expect(dialog).toContainText("v1 进行中会话 0，待写操作 0");
  assert.ok(impactReads>reads);
  await page.screenshot({path:resolve(evidence,"version-switch.png")});
  await dialog.getByRole("button",{name:"取消"}).click();
  observations.push("引擎 PostgreSQL HTTP 响应覆盖 2/2、0/0、0/未知及历史无来源；切换确认重读当前及目标版本。");
  for (const status of [403,503]) {
    impactStatus=status;
    await row(1).getByRole("button",{name:"切换至此版"}).click();
    await expect(dialog).toContainText("v2 进行中会话 未知，待写操作 未知");
    await expect(dialog).toContainText("v1 进行中会话 未知，待写操作 未知");
    await dialog.getByRole("button",{name:"取消"}).click();
    await expect(row(2)).toContainText("未知 / 未知");
    observations.push("重读返回 "+status+" 后清除上一次统计，表格及确认框均显示未知。");
  }
  assert.equal(rollbacks,0);
  assert.deepEqual(errors,[]);
  const report={browser:browser.version(),dataSource:"VersionImpactPostgresTest MVC response from isolated PostgreSQL; loopback UI transport fixture",observations,rollbacks,errors};
  await writeFile(resolve(evidence,"browser.json"),JSON.stringify(report,null,2)+"\n");
  console.log(JSON.stringify(report));
} finally {
  await browser?.close();
  await server.close();
}
