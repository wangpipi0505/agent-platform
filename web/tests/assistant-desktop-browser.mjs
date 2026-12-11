import assert from "node:assert/strict";
import { mkdir, writeFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";
import vue from "@vitejs/plugin-vue";
import { chromium, firefox } from "playwright";

// Read an already completed conversation from the dedicated local AP test app.
// Only the development sign-in issues a POST. The browser is allowed GETs only.
const gateway = process.env.AP_LAYOUT_GATEWAY || "http://127.0.0.1:18080";
const app = process.env.VITE_BUILD_ASSISTANT_APP_CODE || "build_real_1211";
const out = process.env.AP_LAYOUT_EVIDENCE;
const result = [];
const failures = [];
const identity = (await fetch(gateway + "/auth/dev-token", { method:"POST",
  headers:{"Content-Type":"application/json"}, body:"{}" }).then(r => r.json())).data;
assert.ok(identity?.accessToken && identity.user?.roles, "需要本地开发身份读取已有会话");
const vite = await createServer({ root:fileURLToPath(new URL("../", import.meta.url)), configFile:false,
  define:{"import.meta.env.VITE_BUILD_ASSISTANT_APP_CODE": JSON.stringify(app)},
  plugins:[vue()], server:{host:"127.0.0.1",port:0, hmr:false}, logLevel:"error" });
await vite.listen();
if (out) await mkdir(out, { recursive:true });
const address = vite.resolvedUrls.local[0];
const red = process.env.AP_LAYOUT_RED;
try {
  for (const engine of (process.env.AP_LAYOUT_ENGINES || "chrome,firefox").split(",")) {
    const browser = await (engine === "firefox" ? firefox.launch() : chromium.launch({channel:engine}));
    try {
      const sizes = red ? [[1024,768,"light"]] : [
        [1024,768], [1024,680], [1280,800], [1366,768], [1440,900], [1920,1080]
      ].flatMap(([width,height])=>["light","dark"].map(mode=>[width,height,mode]));
      for (const [width,height,theme] of sizes) for (const client of ["sdk","admin"]) {
        const page = await browser.newPage({viewport:{width,height},colorScheme:theme});
        page.setDefaultTimeout(8000);
        const sdk = client === "sdk";
        const record = { engine,version:browser.version(),client,width,height,theme };
        const errors = [];
        const writes = [];
        page.on("pageerror", error => errors.push(error.message));
        await page.exposeFunction("desktopIdentity", () => identity);
        await page.route(/\/(?:admin\/skills|v1\/)/, async route => {
          if (route.request().method() !== "GET") {
            writes.push(route.request().method()); await route.abort(); return;
          }
          const uri = new URL(route.request().url());
          const selected = uri.pathname.match(/\/sessions\/(s_[^/]+)$/);
          if (selected && !uri.search) record.session = selected[1];
          const response = await fetch(gateway + uri.pathname + uri.search, {headers:{Authorization:"Bearer " + identity.accessToken}});
          await route.fulfill({status:response.status, contentType:"application/json", body:await response.text()}).catch(()=>{});
        });
        try {
          await page.goto(address + "tests/assistant-desktop.html?" + new URLSearchParams({client,theme}));
          const entry = page.locator(sdk ? "#host" : "[data-testid=build-assistant-entry]");
          const panel = page.locator(sdk ? ".drawer" : ".assistant-panel");
          const input = panel.locator(sdk ? ".composer textarea" : ".assistant-input textarea");
          const history = panel.locator(sdk ? ".history-pane" : ".history");
          const log = panel.locator(sdk ? ".log" : ".assistant-turns");
          const nav = panel.locator("header nav button");
          const toggleHistory = nav.nth(1), expand = nav.nth(2);
          const isFocused = locator => locator.evaluate(n => n.getRootNode().activeElement === n);
          await entry.focus();
          await entry.press("Enter");
          await input.waitFor();
          assert.ok(await isFocused(input), "键盘打开后焦点在输入框");
          assert.equal((await panel.boundingBox()).width,width < 1200 ? 384 : 440);
          await toggleHistory.click();
          const row = history.locator(sdk ? ".history-list button" : ".history-row").first();
          await row.click();
          await log.locator(".assistant-answer .assistant-md p, .assistant-answer .assistant-md table, .assistant-answer .assistant-md li").first().waitFor();
          await panel.locator(".session-token-meter").getByText(/上下文 (?!—)/).first().waitFor();
          const draft = "未发送的阅读笔记";
          await input.fill(draft);
          const dimensions = () => input.evaluate(n => ({
            height:n.getBoundingClientRect().height, line:parseFloat(getComputedStyle(n).lineHeight),
            padding:parseFloat(getComputedStyle(n).paddingTop) + parseFloat(getComputedStyle(n).paddingBottom),
            overflow:n.scrollHeight - n.clientHeight
          }));
          const one = await dimensions();
          await input.fill(Array(8).fill(draft).join("\n"));
          const eight = await dimensions();
          await input.fill(Array(10).fill(draft).join("\n"));
          const ten = await dimensions();
          record.composer = {one,eight,ten};
          await expand.click();
          record.expandedHistory = await history.isVisible();
          if (!(await history.isVisible())) await toggleHistory.click();
          const historyBox = await history.boundingBox(), logBox = await log.count() ? await log.boundingBox() : null;
          record.historyWidth = historyBox?.width;
          record.bodyVisible = !!logBox && await log.isVisible() && historyBox.x + historyBox.width <= logBox.x + 1;
          record.inputVisible = await input.isVisible();
          assert.ok(Math.abs(one.height - one.line - one.padding) <= 1, "单行高度");
          assert.ok(Math.abs(eight.height - Math.min(eight.line * 8 + eight.padding,height / 4)) <= 1, "八行或四分之一可用高度封顶");
          assert.ok(Math.abs(eight.height - ten.height) <= 1 && ten.overflow > 0, "第九行后内部滚动");
          assert.equal(record.expandedHistory,true,"展开时显示既有历史");
          assert.equal(record.historyWidth,224,"展开历史栏宽度");
          assert.ok(record.bodyVisible && record.inputVisible,"历史、对话和草稿同屏");
          assert.equal(await panel.getAttribute("aria-modal"),"true");
          assert.ok((await input.boundingBox()).y + (await input.boundingBox()).height <= height);
          const bubble = await log.locator(".assistant-answer").first().boundingBox();
          assert.ok(bubble.width <= 761);
          assert.equal(await log.evaluate(n=>n.scrollWidth <= n.clientWidth + 1),true);
          const more = log.locator(".assistant-md-more").first();
          const summary = more.locator("summary");
          await summary.click();
          await more.getByRole("button",{name:"展开阅读"}).click();
          await page.keyboard.press("Escape");
          await panel.locator("dialog[open]").waitFor({state:"hidden"});
          assert.equal(await history.isVisible(),true,"阅读弹层独立关闭");
          await page.keyboard.press("Escape");
          assert.equal(await more.getAttribute("open"),null,"Esc 关闭答案操作并归还摘要焦点");
          assert.ok(await isFocused(summary));
          record.textFont = await log.locator(".assistant-answer .assistant-md").first().evaluate(n=>getComputedStyle(n).fontSize);
          assert.equal(record.textFont,"16px","展开时正文 16px");
          if (sdk) {
            await nav.first().focus();
            await page.evaluate(async () => {
              const {confirmBar} = await import("/assistant.js/src/widget.ts");
              const log = document.querySelector("agent-platform-assistant").shadowRoot.querySelector(".log");
              // Exercise the real confirmation widget without issuing or deciding any business request.
              void confirmBar(log,{title:"键盘回归",message:"检查确认框返回焦点"}).then(answer=>document.body.dataset.decision=String(answer));
            });
            const confirm = panel.getByRole("alertdialog");
            await confirm.waitFor();
            assert.equal(await confirm.getAttribute("aria-modal"),"true");
            const cancel = confirm.getByRole("button",{name:"取消"});
            await cancel.focus();
            await page.keyboard.press("Shift+Tab");
            assert.ok(await isFocused(confirm.getByRole("button",{name:"确认",exact:true})));
            await page.keyboard.press("Escape");
            await confirm.waitFor({state:"hidden"});
            assert.equal(await page.locator("body").getAttribute("data-decision"),"false");
            assert.ok(await isFocused(nav.first()),"取消确认回到原始操作");
          }
          if (out && width === 1024) await page.screenshot({path:out + "/" + [engine,client,width,height,theme].join("-") + ".png"});
          await input.fill(draft);
          assert.ok(Math.abs((await dimensions()).height - one.height) <= 1,"删减后缩回一行");
          await nav.first().focus();
          await page.keyboard.press("Shift+Tab");
          assert.equal(await panel.evaluate(n=>n.contains(n.getRootNode().activeElement)),true,"展开时反向 Tab 留在面板内");
          await page.keyboard.press("Tab");
          assert.ok(await isFocused(nav.first()),"正向 Tab 回到首控件");
          await input.dispatchEvent("keydown",{key:"Escape",keyCode:229,bubbles:true});
          assert.equal(await history.isVisible(),true,"输入法选词保持当前层");
          await input.press("Escape");
          assert.equal(await history.isVisible(),false,"第一层 Esc 收起历史");
          assert.equal(await panel.getAttribute("aria-modal"),"true");
          await input.press("Escape");
          assert.equal((await panel.boundingBox()).width,width < 1200 ? 384 : 440,"第二层 Esc 恢复停靠");
          assert.equal(await input.inputValue(),draft);
          await input.press("Escape");
          assert.ok(await isFocused(entry),"最后一层 Esc 归还原入口焦点");
          await entry.press("Enter");
          assert.equal(await input.inputValue(),draft);
          assert.deepEqual(writes,[]);
          assert.deepEqual(errors,[]);
          console.log(engine,client,width,height,theme,"passed");
        } catch (error) {
          record.error = error.message;
          failures.push(record);
          console.error(engine,client,width,height,theme,error.message.slice(0,300));
        } finally { result.push(record); await page.close(); }
      }
    } finally { await browser.close(); }
  }
} finally {
  await vite.close();
  if (out) await writeFile(out + (red ? "/red-" + red + ".json" : "/matrix.json"), JSON.stringify(result,null,2) + "\n");
}
assert.equal(failures.length,0,"桌面助手浏览器回归失败");
