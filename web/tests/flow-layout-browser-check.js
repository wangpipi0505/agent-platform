async page => {
  const capture = [];
  for (const width of [1440, 1024, 768]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto("http://127.0.0.1:15175/");
    const save = page.getByRole("button", { name: "保存编排" });
    await save.focus();
    const box = await save.boundingBox();
    if (!box || box.x < 0 || box.x + box.width > width) throw new Error("保存按钮越出版面 " + width);
    await page.keyboard.press("Enter");
    const saved = JSON.parse(await page.locator("#saved").textContent());
    if (saved.definition.nodes.length !== 2) throw new Error("键盘保存未提交预期图");
    await page.screenshot({path: "../docs/evidence/2026-12-07-R57-R60/flow-local-" + width + ".png"});
    capture.push({ width, keyboardSave: true });
  }
  return capture;
}
