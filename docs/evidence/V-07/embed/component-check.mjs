import {chromium} from "../../../../web/node_modules/playwright/index.mjs";
import assert from "node:assert/strict";
import {fileURLToPath} from "node:url";

// 隔离组件测试。页面只加载真实 UM 组件与 AP SDK，拦截出票及体验请求，不访问真实登录会话。
const browser=await chromium.launch({channel:"chrome",headless:true});
try {
  const page=await browser.newPage({viewport:{width:1280,height:760}});
  let scripts=0,tickets=0,experience=0;

  await page.route("**/assistant.js",route=>++scripts===1?route.abort():route.continue());
  await page.route("**/system/assistant/ticket",route=>{
    assert.equal(route.request().method(),"POST");
    tickets++;
    return route.fulfill({json:{code:200,ticket:"isolated-ticket"}});
  });
  await page.route("**/v1/apps/um-assistant/experience*",route=>{
    if(route.request().method()==="GET"){
      assert.equal(route.request().headers().authorization,"Bearer isolated-ticket");
      experience++;
    }
    return route.fulfill({headers:{"Access-Control-Allow-Origin":"*","Access-Control-Allow-Headers":"*"},json:{code:"OK",data:{}}});
  });
  await page.route("**/v1/apps/um-assistant/input-schema",route=>route.fulfill({
    headers:{"Access-Control-Allow-Origin":"*","Access-Control-Allow-Headers":"*"},
    json:{code:"OK",data:{type:"CHAT",inputs:[{name:"intent",type:"STRING"}]}}
  }));
  await page.goto("http://127.0.0.1:18071/src/settings.js"); await page.setContent('<div id="app"></div>');
  await page.evaluate(async()=>{
    const component=(await import("/src/layout/components/UserAssistant.vue")).default;
    const source=await (await fetch("/src/layout/components/UserAssistant.vue")).text();
    const url=source.match(/from ["'](\/node_modules\/\.vite\/deps\/vue\.js[^"']*)/)[1];
    const {createApp}=await import(url);
    window.testApp=createApp(component);
    window.testApp.mount("#app");
  });
  await page.getByRole("button",{name:"重试加载助手"}).click({timeout:5000});
  await page.getByRole("button",{name:"打开智能助手"}).click({timeout:5000});
  await page.getByLabel("输入问题").waitFor({timeout:5000});
  await page.waitForLoadState("networkidle");
  await page.getByLabel("intent").waitFor({timeout:2000});
  assert(tickets>0 && experience>0);
  await page.screenshot({path:fileURLToPath(new URL("component-only.png",import.meta.url))});
  await page.evaluate(()=>window.testApp.unmount());
  assert.equal(await page.locator("agent-platform-assistant").count(),0);
  console.log("PASS: retry, real SDK render/open, isolated ticket callback, disposal");
} finally {await browser.close()}
