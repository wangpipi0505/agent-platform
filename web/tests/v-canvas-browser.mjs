import assert from "node:assert/strict";
import { chromium } from "playwright";
import { mkdir, writeFile } from "node:fs/promises";

// 本机 U09 画布样例。只在浏览器内操作，不保存草稿到服务端。
const out = process.env.V_SMOKE_DIR;
if (out) await mkdir(out, { recursive: true });
const browser = await chromium.launch({ channel: "chrome" });
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  await page.goto("http://127.0.0.1:15173/");
  await page.getByRole("button", { name: "进入开发工作台" }).click();
  await page.waitForLoadState("networkidle");
  await page.goto("http://127.0.0.1:15173/#/apps/u09-canvas-walk/orchestration/flow");
  const nodes = page.locator(".x6-node");
  await nodes.nth(3).waitFor();
  const boxes = () => nodes.evaluateAll(items => items.map(item => {
    const { x, y, width, height } = item.querySelector("rect").getBoundingClientRect();
    return [x, y, width, height].map(Math.round);
  }));
  const overlaps = ([a, b, w, h], [x, y, r, s]) =>
    a < x + r - 1 && x < a + w - 1 && b < y + s - 1 && y < b + h - 1;
  const before = await boxes();
  for (let i = 0; i < 2; i++) {
    await page.getByText("添加节点", { exact: false }).first().click();
    await page.getByRole("menuitem", { name: "模型推理 · LLM" }).click();
    await nodes.nth(before.length + i).waitFor();
  }
  await page.getByRole("button", { name: "适应画布" }).click();
  const added = await boxes();
  assert.equal(added.length, before.length + 2);
  for (let i = before.length; i < added.length; i++) {
    assert.ok(!added.slice(0, i).some(box => overlaps(box, added[i])));
  }
  if (out) await page.screenshot({ path: out + "/added.png" });

  // 两端选画布中央的节点，避开覆盖在画布边缘的浮动节点库。
  const id = await nodes.nth(2).getAttribute("data-cell-id");
  const [a, b, w, h] = added[2], [x, y] = added[3];
  await page.mouse.move(a + w / 2, b + h / 2);
  await page.mouse.down();
  await page.mouse.move(x + w / 2, y + h / 2, { steps: 18 });
  await page.mouse.up();
  const moved = await boxes();
  const ids = await nodes.evaluateAll(items => items.map(item => item.getAttribute("data-cell-id")));
  const draggedIndex = ids.indexOf(id);
  assert.ok(draggedIndex >= 0);
  assert.equal(moved.length, added.length);
  assert.notDeepEqual(moved[draggedIndex], added[2]);
  assert.ok(!moved.some((box, i) => i !== draggedIndex && overlaps(box, moved[draggedIndex])));
  if (out) await page.screenshot({ path: out + "/moved.png" });
  await page.keyboard.press("Control+z");
  await page.waitForFunction(([id, x]) =>
    Math.round(document.querySelector('[data-cell-id="' + id + '"] rect').getBoundingClientRect().x) === x,
    [id, a]);
  assert.deepEqual(await boxes(), added);
  if (out) await writeFile(out + "/canvas.json", JSON.stringify({
    before, added, moved, draggedIndex, id, ids, undoRestored: true,
  }, null, 2) + "\n");
  console.log("下拉连加、拖动避让、单次撤销通过");
} finally {
  await browser.close();
}
