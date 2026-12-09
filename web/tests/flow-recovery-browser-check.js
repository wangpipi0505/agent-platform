async page => {
  const recovery = page.getByRole("button", { name: "恢复未提交草稿" });
  const save = page.getByRole("button", { name: "保存编排" });
  async function drag() {
    const box = await page.locator('[data-cell-id="s"]').first().boundingBox();
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.mouse.down();
    await page.mouse.move(box.x + box.width / 2 + 30, box.y + box.height / 2 + 45, { steps: 8 });
    await page.mouse.up();
    await page.waitForFunction(() => localStorage.getItem("draft:fixture-flow") !== null);
  }
  await page.goto("http://127.0.0.1:15175/?component=recovery");
  await page.evaluate(() => { localStorage.clear(); sessionStorage.clear(); });
  await page.reload();
  await save.waitFor();
  await page.reload();
  await save.waitFor();
  if (await recovery.count()) throw new Error("未编辑刷新时出现草稿恢复提示");
  await drag();
  await page.reload();
  await recovery.waitFor();
  await page.getByRole("button", { name: "放弃未提交草稿" }).click();
  await page.reload();
  await save.waitFor();
  if (await recovery.count()) throw new Error("放弃后再次出现草稿恢复提示");
  await drag();
  await page.reload();
  await recovery.click();
  await save.click();
  await page.waitForFunction(() => JSON.parse(sessionStorage.getItem("fixture-flow")).draftRev === 2);
  await page.reload();
  await save.waitFor();
  if (await recovery.count()) throw new Error("保存后仍出现草稿恢复提示");
  return { cleanReload: true, discard: true, recoveredAndSaved: true };
}
