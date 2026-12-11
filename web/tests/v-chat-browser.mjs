import assert from "node:assert/strict";
import { chromium } from "playwright";

// B-06 在本机新建普通会话，分别核对实时消息和重新登录后的快照。
const browser = await chromium.launch({ channel: "chrome", headless: true });
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const login = page.getByText("开发登录", { exact: true });
  const create = page.getByText("新建会话", { exact: true });
  await page.goto("http://127.0.0.1:15174/ap-build-assistant");
  await login.click();
  await create.click();
  await page.getByRole("button", { name: "会话对话", exact: true }).click();
  const question = "如何接入业务 API？验证 " + Date.now();
  await page.getByLabel("对话内容").fill(question);
  await page.getByRole("button", { name: "发送", exact: true }).click();
  const messages = page.locator(".transcript article > :is(p,.answer)");
  await messages.nth(1).waitFor({ timeout: 45000 });
  const reply = await messages.nth(1).innerText();
  assert.ok(reply.trim());
  if (process.env.V_SMOKE_DIR) await page.screenshot({ path: process.env.V_SMOKE_DIR + "/chat.png" });
  await page.reload();
  await login.or(create).first().waitFor();
  if (await login.isVisible()) await login.click();
  await page.locator("aside").getByText(question, { exact: true }).first().click();
  await messages.nth(1).waitFor();
  assert.equal(await messages.first().innerText(), question);
  assert.equal(await messages.nth(1).innerText(), reply);
  console.log("B-06 实时回复与重载快照一致");
} finally {
  await browser.close();
}
