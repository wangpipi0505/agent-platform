import assert from "node:assert/strict";
import { chromium } from "playwright";
import { mkdir, writeFile } from "node:fs/promises";

// 本地 B-01 至 B-05。只保存对账字段，不落盘登录票据或完整任务正文。
const out = process.env.V_SMOKE_DIR;
if (out) await mkdir(out, { recursive: true });
const browser = await chromium.launch({ channel: "chrome", headless: true });
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const shot = async name => {
    if (out) await page.screenshot({ path: out + "/" + name + ".png" });
  };
  await page.goto("http://127.0.0.1:15174/");
  await page.getByText("缺少应用编码", { exact: false }).first().waitFor();
  await shot("root");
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
    const terminal = page.waitForResponse(async response => {
      if (!response.ok() || !/\/v1\/tasks\/[^/]+$/.test(new URL(response.url()).pathname)) return false;
      const { data } = await response.json();
      return data?.state === "SUCCEEDED" && data.goal?.includes("第" + round + "次验证");
    }, { timeout: 60000 });
    const [response] = await Promise.all([
      terminal,
      page.getByRole("button", { name: "发送", exact: true }).click(),
      again.nth(round - 1).waitFor({ timeout: 60000 }),
    ]);
    const { data } = await response.json();
    assert.ok(data.taskId);
    assert.equal(decodeURIComponent(new URL(response.url()).pathname.split("/").at(-1)), data.taskId);
    const card = page.locator(".task-card").nth(round - 1);
    assert.match(await card.innerText(), /成功/);
    const usage = (await card.locator(".task-usage").innerText()).trim();
    const { inputTokens, outputTokens, contextWindow } = data.usage;
    const created = data.createdAt ?? data.created_at;
    const updated = data.updatedAt ?? data.updated_at;
    const seconds = Math.max(1, Math.round((Date.parse(updated) - Date.parse(created)) / 1000));
    assert.ok(contextWindow > 0 && Date.parse(updated) > Date.parse(created), "任务详情须提供窗口及有效起止时间");
    const speed = Math.max(1, Math.round(outputTokens / seconds));
    const percent = Math.round(100 * (inputTokens + outputTokens) / contextWindow);
    assert.equal(usage, `↑${inputTokens} tk · ↓${outputTokens} tk · ≈${speed} tk/s · 上下文 ${percent}%`);
    if (out) {
      const row = { taskId: data.taskId, state: data.state, created, updated, usage: data.usage, displayed: usage };
      await writeFile(out + "/task" + round + ".json", JSON.stringify(row, null, 2) + "\n");
    }
    input += inputTokens;
    output += outputTokens;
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
