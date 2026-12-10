import assert from "node:assert/strict";
import { chromium } from "playwright";

// 使用本机开发登录，拦截模型条目读写以验证大列表和编辑，不修改已绑定模型。
const browser = await chromium.launch({ channel: "chrome" });
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  page.setDefaultTimeout(8000);
  await page.goto("http://127.0.0.1:15173/");
  await page.getByRole("button", { name: "进入开发工作台" }).click();
  await page.waitForLoadState("networkidle");
  let rows, saved;
  await page.route(/\/admin\/model-entries(?:\/[^/?]+)?(?:\?.*)?$/, async route => {
    const req = route.request();
    if (req.method() === "GET") {
      const response = await route.fetch();
      const body = await response.json();
      const sample = body.data[0];
      rows ??= Array.from({ length: 61 }, (_, i) => ({ ...sample, id: i + 90000, displayName: "分页测试 " + i }));
      return route.fulfill({ response, json: { ...body, data: rows } });
    }
    if (req.method() !== "PUT") return route.abort();
    const id = Number(new URL(req.url()).pathname.split("/").at(-1));
    const row = rows.find(r => r.id === id);
    saved = req.postDataJSON();
    Object.assign(row, saved);
    return route.fulfill({ json: { code: "OK", data: row } });
  });
  await page.goto("http://127.0.0.1:15173/#/model/management");
  const tableRows = page.locator(".detail .el-table__body tr");
  await page.getByText("分页测试 0", { exact: true }).waitFor();
  assert.equal(await tableRows.count(), 20);
  const edit = tableRows.first().getByRole("button", { name: "编辑", exact: true });
  await edit.click();
  const dialog = page.getByRole("dialog", { name: "编辑模型条目" });
  const display = dialog.getByLabel("显示名称");
  await display.fill("取消不写入");
  await dialog.getByRole("button", { name: "取消" }).click();
  await edit.click();
  assert.notEqual(await display.inputValue(), "取消不写入");
  await display.fill("回读测试");
  await dialog.getByRole("button", { name: "保存" }).click();
  await dialog.waitFor({ state: "hidden" });
  assert.equal(saved.displayName, "回读测试");
  assert.ok(!("tokenizerUrl" in saved) && !("providerId" in saved));
  await page.getByText("回读测试", { exact: true }).waitFor();
  for (const [size, expected] of [[50, 50], [100, 61], [20, 20]]) {
    await page.locator(".entry-pagination .el-select__wrapper").click();
    await page.getByRole("option", { name: new RegExp("^" + size) }).click();
    assert.equal(await tableRows.count(), expected);
  }
  console.log("61 条浏览器测试数据，编辑、取消、PUT 字段、回读、20/50/100 切换通过");
} finally {
  await browser.close();
}
