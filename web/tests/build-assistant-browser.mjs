import assert from "node:assert/strict";
import { chromium } from "playwright";

// 仅验证面板交互。会话接口使用隔离响应，不触发模型、工具或审批。
const base = process.env.AP_CONSOLE_URL || "http://127.0.0.1:15173/";
const code = process.env.VITE_BUILD_ASSISTANT_APP_CODE || "ap-build-assistant";
const browser = await chromium.launch({ channel: "chrome", headless: true });
try {
  const page = await browser.newPage();
  const entry = page.getByTestId("build-assistant-entry");
  const panel = page.getByTestId("build-assistant-panel");
  const input = panel.getByLabel("向构建助手提问");
  const close = panel.getByLabel("收起构建助手");
  const focused = locator => locator.evaluate(node => node === document.activeElement);
  const opaque = locator => locator.evaluate(node => {
    const style = getComputedStyle(node);
    return style.backgroundColor.startsWith("rgb(") && style.backgroundColor !== "transparent";
  });
  let turns = 0;
  let review = false;
  let reads = 0;
  await page.route("**/v1/runs/isolated/approvals", route => route.fulfill({json:{code:"OK",data:[{runId:"isolated",status:"WAITING_APPROVAL",parameterSnapshot:{actionPlan:{risk:"STANDARD",diff:{applicationNo:"000398",name:"样例草稿",traceId:"hidden-diagnostic"}}}}]}}));
  await page.route("**/admin/runs/isolated", route => route.fulfill({json:{code:"OK",data:{status: reads === 1 ? "WAITING_APPROVAL":"SUCCEEDED"}}}));
  await page.route("**/v1/apps/*/sessions**", async route => {
    const path = new URL(route.request().url()).pathname;
    assert.ok(path.startsWith("/v1/apps/" + code + "/sessions"));
    if (review && path.endsWith("/events")) {
      const events = ++reads === 1 ? [
        { seq: 1, type: "turn/start", data: { turn: 1 } },
        { seq: 2, type: "tool/call", data: { callId: "1", name: "test-draft" } },
        { seq: 3, type: "approval/asked", data: { callId: "1", roles: ["ADMIN"] } },
      ] : [
        { seq: 4, type: "assistant/message", data: { content: "|项目|数量|\n|---|---|\n|草稿|1|" } },
        { seq: 5, type: "turn/end", data: { turn: 1, status: "SUCCEEDED" } },
      ];
      await route.fulfill({ json: { code: "OK", data: { events } } });
    } else if (path.endsWith("/turns")) {
      turns++;
      if (review) return route.fulfill({ json: { code: "OK", data: {runId:"isolated"} } });
      await route.fulfill({ status: 503, json: { code: "TEST_OFFLINE", message: "测试服务不可用" } });
    } else {
      await route.fulfill({ json: { code: "OK", data: { sessionId: "keyboard-test" } } });
    }
  });
  await page.goto(new URL("#/apps", base).href);
  await page.getByRole("button", { name: "进入开发工作台" }).click();
  for (const [width, colorScheme] of [[1024, "light"], [1440, "light"], [390, "dark"]]) {
    await page.setViewportSize({ width, height: 844 });
    await page.emulateMedia({ colorScheme });
    const beforeOpen = turns;
    await entry.focus();
    await page.keyboard.press("Enter");
    await panel.getByText(/你好，我是内置构建助手/).waitFor();
    assert.ok(await opaque(panel), "面板背景不可透明");
    assert.ok(await focused(input), "键盘打开后焦点应在输入框");
    const bounds = await panel.boundingBox();
    assert.ok(bounds.x >= 0 && bounds.x + bounds.width <= width);
    assert.ok(!(await panel.innerText()).includes(code), "普通对话不展示应用编码");
    assert.equal(bounds.x + bounds.width, width);
    if (width >= 1024) assert.equal(bounds.width, width < 1200 ? 384 : 440);
    await input.fill("保留本轮输入");
    await panel.getByRole("button", { name: "展开助手" }).click();
    assert.equal(await input.inputValue(), "保留本轮输入");
    await panel.getByRole("button", { name: "还原侧栏" }).click();
    await input.focus();
    await input.press("Shift+Enter");
    assert.equal(turns, beforeOpen);
    await input.fill("测试问题");
    const before = turns;
    for (const event of [{ key: "Enter", isComposing: true }, { key: "Enter", keyCode: 229 },
                         { key: "Escape", isComposing: true }]) {
      await input.dispatchEvent("keydown", { bubbles: true, ...event });
    }
    assert.equal(await input.inputValue(), "测试问题");
    assert.equal(turns, before);
    await page.keyboard.press("Escape");
    await entry.waitFor();
    assert.ok(await focused(entry), "Escape 收起后应回到入口");
    assert.ok(await opaque(entry), "悬浮入口背景不可透明");
    await entry.press("Space");
    assert.equal(await input.inputValue(), "测试问题");
    await page.keyboard.press("Enter");
    await panel.getByText("测试服务不可用").waitFor();
    assert.equal(turns, before + 1);
    assert.ok(await focused(input), "发送后应能继续键盘操作");
    await close.click();
    assert.ok(await focused(entry), "点击收起也应回焦");
    console.log(width, colorScheme, "passed");
  }
  review = true;
  await entry.click();
  await input.fill("审批演示");
  await input.press("Enter");
  const pending = panel.getByRole("button", { name: "待确认", exact: true });
  await pending.waitFor();
  assert.ok(await pending.isDisabled());
  await panel.getByText("000398", {exact:true}).waitFor({timeout:1200});
  assert.ok(!(await panel.innerText()).includes("hidden-diagnostic"));
  assert.equal(await panel.locator(".assistant-tools li").count(), 1);
  if (process.env.AP_PANEL_SHOTS) await panel.screenshot({ path: process.env.AP_PANEL_SHOTS + "/26-isolated-pending.png" });
  const sent = turns;
  await panel.getByRole("button", { name: "刷新确认结果" }).click();
  await panel.locator("table").waitFor();
  if (process.env.AP_PANEL_SHOTS) await panel.screenshot({ path: process.env.AP_PANEL_SHOTS + "/27-isolated-settled.png" });
  assert.equal(await pending.count(), 0);
  assert.equal(await panel.getByTestId("assistant-approval-hint").count(), 0);
  assert.equal(turns, sent, "刷新确认结果不能再次提交");
  assert.ok(await input.isEditable());
  assert.ok(await panel.locator(".assistant-turns").evaluate(el => el.scrollWidth <= el.clientWidth));
  console.log("approval refresh and narrow table passed");
} finally {
  await browser.close();
}
