const { createRequire } = require("node:module");
const assert = require("node:assert/strict");
const path = require("node:path");
const readline = require("node:readline/promises");
const { chromium } = createRequire(path.join(process.cwd(), "web", "package.json"))("playwright");

const origin = "https://192.168.1.2:18443";
const app = "satellite-planning-assistant";
const pin = process.env.E2_CERT_SPKI;
assert(pin, "Set the verified E2 certificate SPKI fingerprint");

async function main() {
  const read = readline.createInterface({ input: process.stdin, output: process.stdout });
  const browser = await chromium.launch({ channel: "chrome", args: ["--ignore-certificate-errors-spki-list=" + pin] });
  try {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
    const records = [];
    page.on("pageerror", e => console.log("Page error: " + e.message)); page.on("requestfailed", req => console.log("Request failed:", new URL(req.url()).pathname, req.failure()?.errorText));
    page.on("response", async res => {
      const uri = new URL(res.url()).pathname;
      if (!uri.startsWith("/v1/apps/" + app) && !uri.startsWith("/admin/apps") && uri !== "/auth/session" && res.status() < 400) return;
      const row = { path: uri, method: res.request().method(), http: res.status() };
      if (!uri.endsWith("/stream")) {
        const body = await res.json().catch(() => null);
        row.code = body?.code;
        row.traceId = body?.traceId;
        if (uri === "/auth/session") row.roles = body?.data?.roles;
        if (res.status() >= 400) row.message = body?.message;
        row.status = body?.data?.status;
        row.runId = body?.data?.runId;
      }
      records.push(row);
      console.log(JSON.stringify(row));
    });
    await page.goto(origin + "/console/#/apps/" + app + "/run");
    const challenge = page.getByAltText("验证码", { exact: true });
    await challenge.waitFor({ timeout: 12000 }).catch(async error => { console.log("Page URL", page.url(), "Visible text", (await page.locator("body").innerText()).slice(0,500)); throw error; });
    await challenge.evaluate(node => { node.style.width = "320px"; node.style.height = "120px"; });
    await challenge.screenshot({ path: path.join(require("node:os").tmpdir(), "e2-runtime-captcha.png") });
    const answer = await read.question("Read e2-runtime-captcha.png in your temp folder and enter the result: ");
    await page.getByLabel("账号", { exact: true }).fill("admin");
    await page.getByLabel("密码", { exact: true }).fill(process.env.E2_BROWSER_TEST_PASSWORD);
    delete process.env.E2_BROWSER_TEST_PASSWORD;
    await page.locator('input[name="code"]').fill(answer);
    const signIn = page.waitForResponse(res => res.url() === origin + "/auth/browser/login");
    await page.getByRole("button", { name: "登录", exact: true }).click();
    if ((await signIn).status() !== 204) throw Error("Login failed");
    await page.getByRole("textbox", { name: "对话内容", exact: true }).fill("请只回复 E2_OK。");
    const send = page.getByRole("button", { name: "发送", exact: true });
    const posted = page.waitForResponse(res => new URL(res.url()).pathname.endsWith("/turns") && res.request().method() === "POST", { timeout: 12000 }).catch(() => null); await send.click(); await posted;
    await Promise.race([
      page.getByRole("log").getByText("E2_OK", { exact: true }).waitFor({ timeout: 25000 }),
      page.getByRole("log").locator("article").filter({ hasText: "智能体" }).first().waitFor({ timeout: 25000 }),
      page.getByRole("status").filter({ hasText: /权限|授权|失败/ }).first().waitFor({ timeout: 25000 }),
    ]).catch(() => {});
    const result = { assistantMessages: await page.getByRole("log").locator("article").filter({ hasText: "智能体" }).count(),
      requests: records,
      renderedReply: await page.getByRole("log").getByText("E2_OK", { exact: true }).count() > 0,
      alerts: await page.locator(".el-message").allTextContents(),
      status: await page.getByRole("status").allTextContents(),
    };
    console.log(JSON.stringify(result));
    await page.getByRole("button", { name: "退出", exact: true }).click(); assert(!records.some(entry => /\/planning-scenarios$|\/demo-chat$/.test(entry.path)), "正式运行加载时误请求演示入口");
    assert(!records.some(entry => entry.http === 403), "正式运行出现 403");
    assert(records.some(entry => entry.path.endsWith("/turns") && entry.http === 200 && entry.runId), "缺少正式运行回执");
    assert(result.renderedReply, "未看到模型回复");
  } finally {
    read.close();
    await browser.close();
  }
}

main().catch(error => { console.error(error.message); process.exitCode = 1; });
