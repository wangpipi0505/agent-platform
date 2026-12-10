// U09 滚动布局收口 · 双视口走查取证脚本（U09-01/U09-02 判据证据）。
// 用法：cd web && node tests/u09-scroll-walk.mjs [baseUrl]
// 产出：docs/evidence/2026-12-09-U09/ 下 20+ 张截图与 u09-scroll-walk.json 测量原始输出。
// 判据口径：每页 document 级滚动条 0（html 溢出=骨架锁 overflow:hidden）、无横向滚动，
// 滚动只出现在内容区（.content 兜底 / .page-scroll）/ 表体 / 弹层内部；画布页 full-bleed；
// 技能注册向导弹窗整体高度 ≤ 视口（U07 遗留 1118px 收口，台账记录 160）。
import { chromium } from "@playwright/test";
import fs from "node:fs/promises";
import path from "node:path";

const BASE = process.argv[2] || "http://127.0.0.1:15173";
const OUT = path.resolve(import.meta.dirname, "../../docs/evidence/2026-12-09-U09");
const VIEWPORTS = [
  [1440, 900],
  [1280, 800],
];

const evidence = { base: BASE, startedAt: new Date().toISOString(), pages: [], wizard: null, canvas: null, webapp: null, errors: [] };

// 页面级测量：document 溢出（=0 才达标）+ 实际出现滚动的容器清单（应只有内容区/表体/弹层）。
const MEASURE = () => {
  const cls = (el) =>
    typeof el.className === "string" ? el.className.trim().slice(0, 70) : el.tagName;
  const content = document.querySelector(".content");
  return {
    url: location.hash || location.pathname,
    viewport: { w: innerWidth, h: innerHeight },
    htmlOverflowY: getComputedStyle(document.documentElement).overflowY,
    docOverflowY: document.documentElement.scrollHeight - document.documentElement.clientHeight,
    docOverflowX: document.documentElement.scrollWidth - document.documentElement.clientWidth,
    docScrollbarGutter: window.innerWidth - document.documentElement.clientWidth,
    contentScrollPx: content ? content.scrollHeight - content.clientHeight : null,
    scrollers: [...document.querySelectorAll("body *")]
      .map((el) => ({ el, s: getComputedStyle(el) }))
      .filter(
        ({ el, s }) =>
          (s.overflowY === "auto" || s.overflowY === "scroll") &&
          el.clientHeight > 60 &&
          el.scrollHeight > el.clientHeight + 2,
      )
      .slice(0, 10)
      .map(({ el }) => ({ cls: cls(el), overflowPx: el.scrollHeight - el.clientHeight })),
  };
};
// 稳定测量：图表动画/弹层瞬态会瞬时抬高 scrollHeight——隔 1.2s 复测取第二读数。
async function measureSettled(page) {
  const first = await page.evaluate(MEASURE);
  await page.waitForTimeout(1200);
  const second = await page.evaluate(MEASURE);
  return { ...second, transientFirstRead: first.docOverflowY };
}

async function settle(page, ms = 1600) {
  await page.waitForLoadState("domcontentloaded");
  await page.waitForTimeout(ms);
}

const browser = await chromium.launch({ headless: true });
try {
  // —— 登录一次（开发登录/进入开发工作台） ——
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  await page.goto(BASE + "/#/");
  await settle(page, 2500);
  const loginBtn = page.getByRole("button", { name: /进入开发工作台|开发登录|重新连接/ }).first();
  if (await loginBtn.isVisible().catch(() => false)) {
    await loginBtn.click();
    await settle(page, 2500);
  }
  evidence.login = {
    skeletonLock: await page.evaluate(() => getComputedStyle(document.documentElement).overflowY),
    shellVisible: await page.locator(".shell").isVisible().catch(() => false),
  };

  // —— 10 个抽样页（含最长的运行详情/技能详情/向导步）×2 视口 ——
  const samples = [
    { key: "apps", hash: "#/apps", wait: ".data-page" },
    { key: "tasks", hash: "#/tasks", wait: ".page-scroll" },
    { key: "runs", hash: "#/runs", wait: ".data-page" },
    { key: "evaluations", hash: "#/evaluations" },
    { key: "audit", hash: "#/audit" },
    { key: "statistics", hash: "#/statistics" },
    { key: "model-management", hash: "#/model/management", wait: ".data-page" },
    { key: "approvals", hash: "#/approvals", wait: ".data-page" },
    { key: "prompt-templates", hash: "#/model/prompt-templates" },
    { key: "system", hash: "#/system" },
  ];
  for (const [w, h] of VIEWPORTS) {
    await page.setViewportSize({ width: w, height: h });
    for (const sample of samples) {
      const record = evidence.pages.find((p) => p.key === sample.key) || { key: sample.key, viewports: {} };
      if (!evidence.pages.some((p) => p.key === sample.key)) evidence.pages.push(record);
      try {
        await page.goto(`${BASE}/${sample.hash}`);
        await settle(page);
        if (sample.wait) await page.locator(sample.wait).first().waitFor({ timeout: 6000 }).catch(() => {});
        const m = await measureSettled(page);
        const shot = path.join(OUT, "screenshots", `U09-01-${sample.key}-${w}x${h}.png`);
        await page.screenshot({ path: shot, animations: "disabled" });
        m.screenshot = path.relative(path.resolve(OUT, "../.."), shot).replaceAll("\\", "/");
        // 达标口径：骨架锁生效（document 级滚动条机制性为 0）+ 无滚动条沟槽 + 无横向溢出；
        // docOverflowY>0 仅为 html scrollHeight 计数（overflow:hidden 下无滚动条，如实记录）。
        m.pass =
          m.htmlOverflowY === "hidden" && m.docScrollbarGutter === 0 && m.docOverflowX <= 0;
        record.viewports[`${w}x${h}`] = m;
      } catch (error) {
        evidence.errors.push({ page: sample.key, viewport: `${w}x${h}`, error: String(error).slice(0, 300) });
      }
    }
  }

  // —— 运行详情（最长页之一）：从运行记录点首条记录链接 ——
  for (const [w, h] of VIEWPORTS) {
    await page.setViewportSize({ width: w, height: h });
    const record = evidence.pages.find((p) => p.key === "run-detail") || { key: "run-detail", viewports: {} };
    if (!evidence.pages.some((p) => p.key === "run-detail")) evidence.pages.push(record);
    try {
      await page.goto(`${BASE}/#/runs`);
      await settle(page);
      const link = page.locator('a[href*="/runs/r_"]').first();
      if (await link.isVisible().catch(() => false)) {
        await link.click();
        await settle(page, 2200);
        const m = await page.evaluate(MEASURE);
        const shot = path.join(OUT, "screenshots", `U09-01-run-detail-${w}x${h}.png`);
        await page.screenshot({ path: shot, animations: "disabled" });
        m.screenshot = path.relative(path.resolve(OUT, "../.."), shot).replaceAll("\\", "/");
        m.pass = m.htmlOverflowY === "hidden" && m.docScrollbarGutter === 0 && m.docOverflowX <= 0;
        record.viewports[`${w}x${h}`] = m;
      } else {
        record.viewports[`${w}x${h}`] = { skipped: "无运行记录链接（运行列表为空）" };
      }
    } catch (error) {
      evidence.errors.push({ page: "run-detail", viewport: `${w}x${h}`, error: String(error).slice(0, 300) });
    }
  }

  // —— 技能详情（最长页之一）：从技能库点首行 ——
  for (const [w, h] of VIEWPORTS) {
    await page.setViewportSize({ width: w, height: h });
    const record = evidence.pages.find((p) => p.key === "skill-detail") || { key: "skill-detail", viewports: {} };
    if (!evidence.pages.some((p) => p.key === "skill-detail")) evidence.pages.push(record);
    try {
      await page.goto(`${BASE}/#/skills`);
      await settle(page);
      const link = page.locator('a[href*="/skills/"]').first();
      if (await link.isVisible().catch(() => false)) {
        await link.click();
        await settle(page, 2200);
        const m = await page.evaluate(MEASURE);
        const shot = path.join(OUT, "screenshots", `U09-01-skill-detail-${w}x${h}.png`);
        await page.screenshot({ path: shot, animations: "disabled" });
        m.screenshot = path.relative(path.resolve(OUT, "../.."), shot).replaceAll("\\", "/");
        m.pass = m.htmlOverflowY === "hidden" && m.docScrollbarGutter === 0 && m.docOverflowX <= 0;
        record.viewports[`${w}x${h}`] = m;
      } else {
        record.viewports[`${w}x${h}`] = { skipped: "技能库为空" };
      }
    } catch (error) {
      evidence.errors.push({ page: "skill-detail", viewport: `${w}x${h}`, error: String(error).slice(0, 300) });
    }
  }

  // —— U07 遗留收口实测：技能注册向导弹窗（走满 6 步到最长「检查注册」步，逐步测弹窗高） ——
  for (const [w, h] of VIEWPORTS) {
    await page.setViewportSize({ width: w, height: h });
    const steps = [];
    try {
      await page.goto(`${BASE}/#/skills`);
      await settle(page);
      await page.getByRole("button", { name: "注册技能" }).first().click();
      await page.locator(".el-dialog").waitFor({ timeout: 6000 });
      const snapshot = async () => {
        const m = await page.evaluate(() => {
          const dlg = document.querySelector(".el-dialog");
          const body = document.querySelector(".el-dialog__body");
          const overlay = document.querySelector(".el-overlay-dialog");
          const wizardBody = document.querySelector(".wizard-body");
          const rect = (el) => (el ? { h: Math.round(el.getBoundingClientRect().height), top: Math.round(el.getBoundingClientRect().top), bottom: Math.round(el.getBoundingClientRect().bottom) } : null);
          return {
            viewportH: innerHeight,
            dialog: rect(dlg),
            dialogFitsViewport: dlg ? dlg.getBoundingClientRect().bottom <= innerHeight + 1 && dlg.getBoundingClientRect().top >= -1 : null,
            overlayScroll: overlay ? overlay.scrollHeight - overlay.clientHeight : null,
            bodyScrolls: wizardBody ? wizardBody.scrollHeight - wizardBody.clientHeight : null,
            bodyRect: rect(wizardBody || body),
          };
        });
        const idx = steps.length;
        const shot = path.join(OUT, "screenshots", `U09-01-wizard-step${idx + 1}-${w}x${h}.png`);
        await page.screenshot({ path: shot, animations: "disabled" });
        m.screenshot = path.relative(path.resolve(OUT, "../.."), shot).replaceAll("\\", "/");
        steps.push(m);
      };
      await snapshot(); // 第1步 基本信息
      const next = async () => {
        await page.getByRole("button", { name: "下一步" }).click();
        await page.waitForTimeout(600);
      };
      await page.getByLabel("技能编码").fill("u09_walk_skill");
      await page.getByLabel("技能名称").fill("U09走查技能");
      await next(); // → 接口连接
      await snapshot();
      await page.getByLabel(/调用端点/).fill("https://fixture.example.com/api");
      await next(); // → 输入输出
      await snapshot();
      await next(); // → 执行属性
      await snapshot();
      await next(); // → 权限守卫
      await snapshot();
      await next(); // → 检查注册（最长步）
      await page.waitForTimeout(800);
      await snapshot();
    } catch (error) {
      evidence.errors.push({ page: "wizard", viewport: `${w}x${h}`, error: String(error).slice(0, 300) });
    }
    const allFit = steps.length > 0 && steps.every((s) => s.dialogFitsViewport === true && s.overlayScroll <= 0);
    evidence.wizard = evidence.wizard || {};
    evidence.wizard[`${w}x${h}`] = { steps, allStepsFitViewport: allFit };
    await page.keyboard.press("Escape").catch(() => {});
    await page.waitForTimeout(400);
  }

  // —— U09-02：编排画布 full-bleed（专用 FLOW 验证应用 u09-canvas-walk → 编排锚点） ——
  const flowApp = process.env.U09_FLOW_APP || "u09-canvas-walk";
  for (const [w, h] of VIEWPORTS) {
    await page.setViewportSize({ width: w, height: h });
    try {
      await page.goto(`${BASE}/#/apps/${flowApp}/orchestration/flow`);
      await page.locator(".canvas-layout").waitFor({ timeout: 15000 });
      await page.waitForTimeout(1800); // X6 zoomToFit 稳定
      const m = await page.evaluate(() => {
        const cls = (el) =>
          typeof el.className === "string" ? el.className.trim().slice(0, 70) : el.tagName;
        const box = (el) => {
          const r = el.getBoundingClientRect();
          return { top: Math.round(r.top), bottom: Math.round(r.bottom), height: Math.round(r.height), width: Math.round(r.width) };
        };
        const canvas = document.querySelector(".canvas");
        const layout = document.querySelector(".canvas-layout");
        const content = document.querySelector(".workspace-content");
        const palette = document.querySelector(".node-palette");
        const panel = document.querySelector(".properties-panel");
        return {
          url: location.hash,
          viewport: { w: innerWidth, h: innerHeight },
          htmlOverflowY: getComputedStyle(document.documentElement).overflowY,
          docOverflowY: document.documentElement.scrollHeight - document.documentElement.clientHeight,
          docOverflowX: document.documentElement.scrollWidth - document.documentElement.clientWidth,
          docScrollbarGutter: window.innerWidth - document.documentElement.clientWidth,
          scrollers: [...document.querySelectorAll("body *")]
            .map((el) => ({ el, s: getComputedStyle(el) }))
            .filter(({ el, s }) => (s.overflowY === "auto" || s.overflowY === "scroll") && el.clientHeight > 60 && el.scrollHeight > el.clientHeight + 2)
            .slice(0, 10)
            .map(({ el }) => ({ cls: cls(el), overflowPx: el.scrollHeight - el.clientHeight })),
          canvasBox: box(canvas),
          layoutBox: box(layout),
          contentBox: box(content),
          canvasFillsContent: canvas && content ? canvas.getBoundingClientRect().bottom <= content.getBoundingClientRect().bottom + 1 && canvas.getBoundingClientRect().height > 200 : null,
          palettePosition: palette ? getComputedStyle(palette).position : null,
          panelPosition: panel ? getComputedStyle(panel).position : null,
          layoutColumns: layout ? getComputedStyle(layout).gridTemplateColumns : null,
        };
      });
      const shot = path.join(OUT, "screenshots", `U09-02-canvas-fullbleed-${w}x${h}.png`);
      await page.screenshot({ path: shot, animations: "disabled" });
      m.screenshot = path.relative(path.resolve(OUT, "../.."), shot).replaceAll("\\", "/");
      m.pass =
        m.htmlOverflowY === "hidden" && m.docScrollbarGutter === 0 && m.docOverflowX <= 0 && m.canvasFillsContent === true;
      evidence.canvas = evidence.canvas || {};
      evidence.canvas[`${w}x${h}`] = m;
    } catch (error) {
      evidence.errors.push({ page: "canvas", viewport: `${w}x${h}`, error: String(error).slice(0, 300) });
    }
  }

  await page.close();

  // —— webapp（15174）骨架锁无害性抽查：登录后消息流壳 100dvh、document 无滚动 ——
  const webappBase = BASE.replace("15173", "15174");
  if (webappBase !== BASE) {
    const wpage = await browser.newPage({ viewport: { width: 1440, height: 900 } });
    try {
      await wpage.goto(webappBase + "/#/satellite-planning-assistant");
      await wpage.waitForTimeout(2500);
      const btn = wpage.getByRole("button", { name: /开发登录|连接门户/ }).first();
      if (await btn.isVisible().catch(() => false)) {
        await btn.click();
        await wpage.waitForTimeout(2500);
      }
      const m = await wpage.evaluate(() => ({
        htmlOverflowY: getComputedStyle(document.documentElement).overflowY,
        docOverflowY: document.documentElement.scrollHeight - document.documentElement.clientHeight,
        docOverflowX: document.documentElement.scrollWidth - document.documentElement.clientWidth,
      }));
      const shot = path.join(OUT, "screenshots", "U09-01-webapp-exception-1440x900.png");
      await wpage.screenshot({ path: shot, animations: "disabled" });
      m.screenshot = path.relative(path.resolve(OUT, "../.."), shot).replaceAll("\\", "/");
      evidence.webapp = m;
    } catch (error) {
      evidence.errors.push({ page: "webapp", error: String(error).slice(0, 300) });
    } finally {
      await wpage.close();
    }
  }

  evidence.finishedAt = new Date().toISOString();
  evidence.summary = {
    pageViewportsMeasured: evidence.pages.reduce((n, p) => n + Object.keys(p.viewports).length, 0),
    pageAllPass: evidence.pages.every((p) => Object.values(p.viewports).every((v) => v.pass !== false)),
    wizardAllFit: !evidence.wizard || Object.values(evidence.wizard).every((v) => v.allStepsFitViewport !== false),
    canvasPass: !evidence.canvas || Object.values(evidence.canvas).every((v) => v.pass !== false),
    errorCount: evidence.errors.length,
  };
  await fs.writeFile(path.join(OUT, "u09-scroll-walk.json"), JSON.stringify(evidence, null, 2));
  console.log(JSON.stringify(evidence.summary, null, 2));
} finally {
  await browser.close();
}
