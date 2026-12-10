import assert from "node:assert/strict";
import { chromium } from "playwright";
import { mkdir } from "node:fs/promises";

// 本地 B-02 至 B-05。会发起两次只读引导任务，截图仅写入显式指定的目录。
const out = process.env.V_SMOKE_DIR;
if (out) await mkdir(out, { recursive: true });
const browser = await chromium.launch({ channel: "chrome", headless: true });
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const shot = async name => {
    if (out) await page.screenshot({ path: out + "/" + name + ".png" });
  };
  await page.goto("http://127.0.0.1:15174/ap-build-assistant");
  await page.getByText("开发登录", { exact: true }).click();
  await page.getByText("执行任务", { exact: true }).click();
  await page.getByText("Agent 执行", { exact: true }).click();
  await page.getByText("新建会话", { exact: true }).click();
  const entry = page.getByPlaceholder("描述本次目标", { exact: false });
  const again = page.getByText("带回会话草稿重新提交", { exact: true });
  const total = page.locator(".session-usage");
  let input = 0, output = 0;
  for (let round = 1; round <= 2; round++) {
    await entry.fill("怎么把业务 API 接入成技能？第" + round + "次验证");
    await page.getByRole("button", { name: "发送", exact: true }).click();
    await again.nth(round - 1).waitFor({ timeout: 60000 });
    const card = page.locator(".task-card").nth(round - 1);
    assert.match(await card.innerText(), /成功/);
    const usage = await card.locator(".task-usage").innerText();
    const match = usage.match(/↑(\d+) tk · ↓(\d+) tk · ≈[\d.]+ tk\/s · 上下文 [\d.]+%/);
    assert.ok(match, usage);
    input += Number(match[1]);
    output += Number(match[2]);
    assert.equal(await total.count(), 1);
    assert.equal(await total.innerText(), "本次会话 ↑" + input + " tk · ↓" + output + " tk · " + round + " 轮");
    console.log(await card.innerText(), await total.innerText());
    await shot("task" + round);
  }
  await again.last().click();
  assert.match(await entry.inputValue(), /第2次验证/);
  assert.equal(await page.locator('.composer input[value="AGENT"]').isChecked(), true);
  await shot("reissue");
  await page.getByText("新建会话", { exact: true }).click();
  await entry.waitFor();
  assert.equal(await total.count(), 0);
  assert.equal(await entry.inputValue(), "");
  assert.equal(await again.count(), 0);
} finally {
  await browser.close();
}
