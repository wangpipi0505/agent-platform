# U13 取证驱动（复制到 web/.u13-tmp/ 后执行；复现步骤见本目录 README.md）
# 用法：node collect.mjs —— 输出 U13-浏览器实测报告.json + shots/*.png
import { chromium } from "@playwright/test";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";

const webRoot = path.resolve(import.meta.dirname, "..");
const evidence = path.resolve(webRoot, "../docs/evidence/2026-12-09-U13");
const shots = path.join(evidence, "shots");
const base = "http://127.0.0.1:25199";
const report = { compat: {}, lineA: {}, guard: {}, lineB: {}, snippet: {}, consoleErrors: [] };

const browser = await chromium.launchPersistentContext(
  path.join(os.tmpdir(), "u13-evidence-chrome-profile"),
  { executablePath: "C:/Program Files/Google/Chrome/Application/chrome.exe", headless: true, viewport: { width: 1440, height: 900 } },
);

try {
  await fs.mkdir(shots, { recursive: true });
  const page = await browser.newPage();
  page.on("console", (msg) => {
    if (msg.type() === "warning" || msg.type() === "error") report.consoleErrors.push({ type: msg.type(), text: msg.text() });
  });
  page.on("pageerror", (e) => report.consoleErrors.push({ type: "pageerror", text: e.message }));

  const openAndWait = async (url) => {
    await page.goto(url);
    await page.waitForFunction(() => window.__loaded === true, null, { timeout: 15000 });
    await page.waitForTimeout(400);
  };
  const openDrawer = async () => {
    await page.locator("agent-platform-assistant .ball").click();
    await page.waitForTimeout(300);
  };
  const probe = () =>
    page.evaluate(() => {
      const root = document.querySelector("agent-platform-assistant").shadowRoot;
      const pick = (el, props) => {
        if (!el) return null;
        const cs = getComputedStyle(el);
        return Object.fromEntries(props.map((p) => [p, cs.getPropertyValue(p)]));
      };
      const ball = root.querySelector(".ball");
      const drawer = root.querySelector(".drawer");
      const bubble = root.querySelector(".bubble");
      const send = root.querySelector(".send");
      const input = root.querySelector("textarea");
      const title = root.querySelector(".drawer header strong");
      const styles = root.querySelectorAll("style");
      return {
        styleElements: [...styles].map((s) => s.getAttribute("data-assistant-theme") === "" ? "theme" : s.getAttribute("data-preview-frame") === "" ? "frame" : "base"),
        ball: { text: ball?.textContent, aria: ball?.getAttribute("aria-label"), ...pick(ball, ["background-color", "color", "left", "right", "border-radius"]) },
        drawer: { title: title?.textContent, ...pick(drawer, ["background-color", "left", "right"]) },
        bubble: pick(bubble, ["background-color", "border-radius", "padding-top", "padding-bottom"]),
        send: pick(send, ["background-color", "color", "border-radius"]),
        input: pick(input, ["background-color", "border-radius", "color"]),
        error: root.querySelector(".error")?.textContent.slice(0, 80) ?? "",
      };
    });

  // —— U13-01 向后兼容：old/new 不传 theme，五处目检 + 像素 diff ——
  for (const bundle of ["old", "new"]) {
    await openAndWait(`${base}/compat.html?bundle=${bundle}`);
    report.compat[bundle] = { launcher: await probe() };
    await page.screenshot({ path: path.join(shots, `U13-01-compat-${bundle}-launcher.png`) });
    await openDrawer();
    report.compat[bundle].drawer = await probe();
    await page.screenshot({ path: path.join(shots, `U13-01-compat-${bundle}-drawer.png`) });
  }
  const oldL = report.compat.old.launcher, newL = report.compat.new.launcher;
  const oldD = report.compat.old.drawer, newD = report.compat.new.drawer;
  report.compat.checks = {
    launcherIdentical: JSON.stringify(oldL) === JSON.stringify(newL),
    drawerIdentical: JSON.stringify(oldD) === JSON.stringify(newD),
    newBundleInjectsNoThemeStyle: !newL.styleElements.includes("theme"),
  };

  // 像素 diff（阈值口径 U13-01 <0.1%）：把两组截图拷进可服务目录后在页内 canvas 逐像素比对。
  const tmpShots = path.join(webRoot, ".u13-tmp", "shots");
  await fs.mkdir(tmpShots, { recursive: true });
  for (const name of ["U13-01-compat-old-drawer.png", "U13-01-compat-new-drawer.png", "U13-01-compat-old-launcher.png", "U13-01-compat-new-launcher.png"])
    await fs.copyFile(path.join(shots, name), path.join(tmpShots, name));
  const pixelDiff = await page.evaluate(async () => {
    const load = async (src) => {
      const img = new Image();
      img.src = src;
      await img.decode();
      const canvas = document.createElement("canvas");
      canvas.width = img.width;
      canvas.height = img.height;
      canvas.getContext("2d").drawImage(img, 0, 0);
      return canvas;
    };
    const compare = async (a, b) => {
      const ca = await load(a);
      const cb = await load(b);
      if (ca.width !== cb.width || ca.height !== cb.height) return { error: "尺寸不一致" };
      const da = ca.getContext("2d").getImageData(0, 0, ca.width, ca.height).data;
      const db = cb.getContext("2d").getImageData(0, 0, cb.width, cb.height).data;
      let diff = 0;
      const tol = 2;
      for (let i = 0; i < da.length; i += 4) {
        if (
          Math.abs(da[i] - db[i]) > tol ||
          Math.abs(da[i + 1] - db[i + 1]) > tol ||
          Math.abs(da[i + 2] - db[i + 2]) > tol ||
          Math.abs(da[i + 3] - db[i + 3]) > tol
        )
          diff++;
      }
      return { width: ca.width, height: ca.height, totalPixels: ca.width * ca.height, diffPixels: diff, diffRatio: +(diff / (ca.width * ca.height)).toFixed(6) };
    };
    return {
      launcher: await compare("/shots/U13-01-compat-old-launcher.png", "/shots/U13-01-compat-new-launcher.png"),
      drawer: await compare("/shots/U13-01-compat-old-drawer.png", "/shots/U13-01-compat-new-drawer.png"),
    };
  });
  report.compat.pixelDiff = pixelDiff;

  // —— U13-02 线 A：full 主题注入 + 即时换肤 ——
  await openAndWait(`${base}/theme.html?case=full`);
  report.lineA.full = await probe();
  await page.screenshot({ path: path.join(shots, "U13-02-theme-full-drawer.png") });
  // 即时换肤：同一宿主页换一组参数重新 init（无 mount 参数时旧实例由宿主清理），
  // 验证换肤生效链路（注入样式文本整体重写）。
  await page.evaluate(() => {
    document.querySelectorAll("agent-platform-assistant").forEach((h) => h.remove());
    window.AIAssistant.init({
      endpoint: "https://stub.local",
      appCode: "orders",
      ticket: () => Promise.resolve("stub-ticket"),
      theme: { brandColor: "#16a34a", radius: 16, density: "cozy", position: "br", mode: "dark" },
    });
  });
  await page.waitForTimeout(300);
  await openDrawer();
  report.lineA.reskin = await probe();
  await page.screenshot({ path: path.join(shots, "U13-02-theme-reskin-green.png") });

  // —— U13-04 对比度护栏：#777 底+白字 → 自动回退 + console 提示 ——
  await openAndWait(`${base}/theme.html?case=guard`);
  report.guard.probe = await probe();
  await page.screenshot({ path: path.join(shots, "U13-04-guard-777.png") });
  report.guard.consoleWarnings = report.consoleErrors.filter((c) => c.text.includes("agent-platform-assistant"));

  // —— mode=light 派生 ——
  await openAndWait(`${base}/theme.html?case=light`);
  report.lineA.light = await probe();
  await page.screenshot({ path: path.join(shots, "U13-02-theme-light.png") });

  // —— U13-03 线 B：风格图提色（GSA 风格合成图/纯白底/绿色系） ——
  await page.goto(`${base}/extract.html`);
  await page.waitForFunction(() => window.__harnessReady === true && window.__sdkReady === true, null, { timeout: 20000 });
  const gsa = await page.evaluate(async () => await window.__extract("gsa"));
  report.lineB.gsa = gsa;
  await page.evaluate((draft) => window.__applyDraft(draft), gsa.draft);
  await page.waitForTimeout(300);
  await page.screenshot({ path: path.join(shots, "U13-03-lineB-gsa-draft.png") });
  await page.locator("agent-platform-assistant .ball").click();
  await page.waitForTimeout(300);
  report.lineB.gsaProbe = await probe();
  await page.screenshot({ path: path.join(shots, "U13-03-lineB-gsa-applied.png") });
  const white = await page.evaluate(async () => await window.__extract("white"));
  report.lineB.whiteFallback = { fallback: white.fallback, brand: white.brand, swatches: white.swatches.length };
  const green = await page.evaluate(async () => await window.__extract("green"));
  report.lineB.green = { brand: green.brand, hue: green.hue, fallback: green.fallback };

  // —— 复制 init 片段：生成→落盘→作为独立宿主页打开（复制即用验证） ——
  const snippet = await page.evaluate(() => window.__snippet());
  report.snippet.generatedChars = snippet.length;
  await fs.writeFile(path.join(evidence, "U13-02-复制init片段.html"), snippet, "utf8");
  // 复制即用：以生成的片段为宿主页（仅占位符地址换成可加载资源：
  // SDK script→本地构建产物、endpoint→stub、ticket→stub，其余逐字不变）
  const hostHtml = snippet
    .replace(/<script src="[^"]*\/static\/assistant\.js"><\/script>/, '<script src="/new-assistant.js"></script>')
    .replace(/endpoint: "[^"]*"/, 'endpoint: "https://stub.local"')
    .replace(
      /ticket: function \(\) \{[\s\S]*?\n    \},/,
      'ticket: function () { return Promise.resolve("stub-ticket"); },',
    );
  await fs.writeFile(path.join(webRoot, ".u13-tmp", "snippet-host.html"), hostHtml, "utf8");
  await page.goto(`${base}/snippet-host.html`);
  await page.waitForTimeout(600);
  await page.locator("agent-platform-assistant .ball").click();
  await page.waitForTimeout(300);
  report.snippet.hostProbe = await probe();
  await page.screenshot({ path: path.join(shots, "U13-02-snippet-host.png") });

  await fs.writeFile(path.join(evidence, "U13-浏览器实测报告.json"), JSON.stringify(report, null, 2), "utf8");
  console.log(JSON.stringify(report, null, 2));
} finally {
  await browser.close();
}
