import assert from "node:assert/strict";
import { chromium } from "playwright";

const browser = await chromium.launch({channel:"chrome"});
try {
  const page = await browser.newPage();
  // Keep each event GET pending until the caller cancels; writes are ordinary isolated receipts.
  await page.addInitScript(() => {
    const real = window.fetch;
    window.reads = {started:0, active:0, cancelled:0, peak:0, posts:0};
    window.fetch = function(input, init) {
      const url = new URL(typeof input === "string" ? input : input.url, location.href);
      if (/\/sessions\/connection-session\/events$/.test(url.pathname)) {
        const signal = init?.signal ?? input.signal;
        const s = window.reads; s.started++; s.active++; s.peak = Math.max(s.peak, s.active);
        return new Promise((resolve,reject) => {
          const end = () => {s.active--;s.cancelled++;reject(new DOMException("Closed","AbortError"));};
          if(signal.aborted) end(); else signal.addEventListener("abort",end,{once:true});
        });
      }
      if (url.pathname.endsWith("/turns") && (init?.method ?? input.method) === "POST") window.reads.posts++;
      return real.apply(this,arguments);
    };
  });
  await page.route("**/v1/apps/*/sessions", route=>route.fulfill({json:{code:"OK",data:{sessionId:"connection-session"}}}));
  await page.route("**/v1/apps/*/sessions/connection-session/turns",route=>route.fulfill({json:{code:"OK",data:{runId:"connection-run"}}}));
  await page.goto(new URL("#/apps", process.env.AP_CONSOLE_URL || "http://127.0.0.1:15203/").href);
  await page.getByRole("button",{name:"进入开发工作台"}).click();
  const entry=page.getByTestId("build-assistant-entry"), panel=page.getByTestId("build-assistant-panel");
  await entry.click();await panel.getByLabel("向构建助手提问").fill("连接释放测试");await panel.getByRole("button",{name:"发送"}).click();
  for(let i=1;i<=52;i++) {
    await page.waitForFunction(expected => window.reads.started >= expected, i);
    await panel.getByLabel("收起构建助手").click();
    const counts=await page.evaluate(()=>({...window.reads}));
    assert.equal(counts.active,0,"面板收起时中止在途只读连接");
    if(i<52) await entry.click();
  }
  const result=await page.evaluate(()=>window.reads);
  assert.deepEqual(result,{started:52,active:0,cancelled:52,peak:1,posts:1});
  console.log(JSON.stringify(result));
} finally {await browser.close();}
