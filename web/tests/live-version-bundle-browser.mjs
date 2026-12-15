import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { chromium } from "playwright";

const { values } = parseArgs({ options: {
  origin: { type: "string" }, output: { type: "string" }, tenant: { type: "string" },
  app: { type: "string" }, version: { type: "string" }, draft: { type: "string" },
  publisher: { type: "string" }, reader: { type: "string" }, scoped: { type: "string" },
  disabled: { type: "boolean" },
} });
const base = new URL(values.origin);
assert.ok(base.protocol === "http:" && base.hostname === "127.0.0.1" && base.href === base.origin + "/");
assert.ok(values.output && values.tenant && values.publisher && values.app && /^[A-Za-z0-9_-]+$/.test(values.app));
const version = Number(values.version);
assert.ok(Number.isSafeInteger(version) && version > 0);
const files = ["bundle.tar.zst", "release-trust.json", "release-trust.sig", "SHA256SUMS"];
const tickets = {};
for (const kind of ["publisher", "reader", "scoped"]) {
  if (!values[kind]) continue;
  const key = "AGENT_VERSION_BROWSER_" + kind.toUpperCase();
  const ticket = process.env[key];
  delete process.env[key];
  if (!/^[\w-]+\.[\w-]+\.[\w-]+$/.test(ticket || "")) throw new Error("Supply the local IAM ticket for " + kind);
  tickets[kind] = ticket;
}

await mkdir(values.output, { recursive: true });
const browser = await chromium.launch({ channel: "chrome", headless: true });
const sha256 = (bytes) => createHash("sha256").update(bytes).digest("hex");
const workspace = app => base.origin + "/#/apps/" + encodeURIComponent(app);
const responseAt = (page, method, path) => page.waitForResponse(response => {
  const url = new URL(response.url());
  return url.origin === base.origin && url.pathname === path && response.request().method() === method;
}, { timeout: 30000 });
const action = (page, name) => page.getByRole("button", { name, exact: true });

async function successful(response) {
  const body = await response.json();
  assert.equal(response.status(), 200, JSON.stringify({ path: new URL(response.url()).pathname, code: body.code }));
  assert.equal(body.code, "OK");
  return body.data;
}

async function pageFor(kind, app) {
  const context = await browser.newContext({ acceptDownloads: true, viewport: { width: 1500, height: 1050 } });
  await context.addInitScript(token => {
    window.agentPlatformPortal = { getAccessToken: async () => token, onSessionChanged: () => () => {} };
  }, tickets[kind]);
  const page = await context.newPage();
  page.setDefaultTimeout(20000);
  const [session] = await Promise.all([
    responseAt(page, "GET", "/auth/session").then(successful),
    page.goto(workspace(app)),
  ]);
  assert.equal(session.tenantId, values.tenant);
  assert.equal(session.principalId, values[kind]);
  return { page, session };
}

async function saveFiles(page, dialog, selection, receipt, target) {
  await mkdir(target, { recursive: true });
  const release = receipt.releaseId.slice(7);
  const checks = {};
  for (const file of files) {
    const path = selection.path + "/" + release + "/" + file;
    const [response, download] = await Promise.all([
      responseAt(page, "GET", path),
      page.waitForEvent("download", { timeout: 30000 }),
      action(dialog, "下载 " + file).click(),
    ]);
    assert.equal(response.status(), 200);
    assert.equal(new URL(response.url()).search, selection.query);
    const headers = await response.allHeaders();
    assert.equal(headers["content-type"], "application/octet-stream");
    assert.match(headers["cache-control"] || "", /\bno-store\b/);
    assert.equal(download.suggestedFilename(), file);
    assert.ok(headers["content-disposition"]?.includes(file));
    const filePath = join(target, file);
    await download.saveAs(filePath);
    const bytes = await readFile(filePath);
    assert.ok(bytes.equals(await response.body()), "Browser saved different bytes for " + file);
    checks[file] = { bytes: bytes.length, sha256: sha256(bytes) };
  }
  assert.equal("sha256:" + checks[files[0]].sha256, receipt.archiveSha256);
  assert.equal(await readFile(join(target, "SHA256SUMS"), "utf8"), checks[files[0]].sha256 + "  bundle.tar.zst\n");
  assert.equal(JSON.parse(await readFile(join(target, "release-trust.json"), "utf8")).version, receipt.trustVersion);
  assert.equal(checks["release-trust.sig"].bytes, 64);
  return checks;
}

async function openExport(page, candidate, profile) {
  const row = page.getByRole("row").filter({ has: page.getByRole("cell", { name: candidate, exact: true }) });
  await action(row, "导出离线包").click();
  const dialog = page.getByRole("dialog", { name: "导出离线包 · v" + version });
  assert.ok(await dialog.getByRole("radio", { name: "lite", exact: true }).isChecked());
  if (profile === "full") await dialog.getByText("full", { exact: true }).click();
  return dialog;
}

async function exported(page, selection, profile) {
  const dialog = await openExport(page, selection.candidate, profile);
  const [[request, receipt]] = await Promise.all([
    responseAt(page, "POST", selection.path).then(async response =>
      [response.request(), await successful(response)]),
    action(dialog, "导出离线包").click(),
  ]);
  assert.equal(new URL(request.url()).search, selection.query);
  assert.deepEqual(request.postDataJSON(), { profile });
  assert.equal(receipt.appCode, values.app);
  assert.equal(receipt.versionNo, version);
  assert.equal(receipt.candidateSha256, selection.candidate);
  assert.equal(receipt.profile, profile);
  assert.match(receipt.releaseId, /^sha256:[0-9a-f]{64}$/);
  assert.match(receipt.archiveSha256, /^sha256:[0-9a-f]{64}$/);
  await dialog.getByText(receipt.releaseId, { exact: true }).waitFor();
  await dialog.getByText(receipt.archiveSha256, { exact: true }).waitFor();
  const target = join(values.output, profile);
  const downloads = await saveFiles(page, dialog, selection, receipt, target);
  await writeFile(join(target, "receipt.json"), JSON.stringify(receipt, null, 2), "utf8");
  await dialog.screenshot({ path: join(target, "dialog.png") });
  await action(dialog, "关闭").click();
  await dialog.waitFor({ state: "hidden" });
  return { receipt, downloads };
}

async function denied(kind, selection, receipt) {
  const { page, session } = await pageFor(kind, values.app);
  if (kind === "reader") assert.ok(!session.capabilities.includes("agent.publish"));
  const blocked = await page.evaluate(async ({ post, get }) => {
    const token = await window.agentPlatformPortal.getAccessToken();
    const send = async (path, method) => {
      const response = await fetch(path, { method, credentials: "omit", redirect: "error",
        headers: { Authorization: "Bearer " + token, "Content-Type": "application/json" },
        body: method === "POST" ? JSON.stringify({ profile: "lite" }) : undefined });
      return { status: response.status, code: (await response.json()).code };
    };
    return Promise.all([send(post, "POST"), send(get, "GET")]);
  }, { post: selection.path + selection.query,
    get: selection.path + "/" + receipt.releaseId.slice(7) + "/bundle.tar.zst" + selection.query });
  assert.deepEqual(blocked, Array(2).fill({ status: 403, code: "PLATFORM_CAPABILITY_DENIED" }));
  assert.equal(await action(page, "导出离线包").count(), 0);
  await page.screenshot({ path: join(values.output, kind + "-denied.png") });
  return { principal: session.principalId, export: blocked[0], download: blocked[1] };
}

let currentPage;
try {
  const { page, session } = await pageFor("publisher", values.app);
  currentPage = page;
  assert.ok(session.capabilities.includes("agent.publish"));
  const api = `/admin/apps/${values.app}/versions`;
  const [published] = await Promise.all([
    responseAt(page, "GET", api).then(successful),
    page.reload(),
  ]);
  const candidate = published.find(row => row.versionNo === version)?.candidateSha256;
  assert.match(candidate, /^[a-f0-9]{64}$/);
  const selection = { candidate, path: api + "/" + version + "/bundles",
    query: "?" + new URLSearchParams({ candidateSha256: candidate }) };
  let outcome;
  if (values.disabled) {
    const dialog = await openExport(page, candidate, "lite");
    const [reply] = await Promise.all([
      responseAt(page, "POST", selection.path).then(async response => ({ status: response.status(), body: await response.json() })),
      action(dialog, "导出离线包").click(),
    ]);
    assert.equal(reply.status, 404);
    assert.equal(reply.body.code, "BUNDLE_EXPORT_DISABLED");
    await dialog.getByRole("alert").getByText("当前部署未启用离线导出", { exact: true }).waitFor();
    assert.equal(await dialog.getByRole("button", { name: /^下载 / }).count(), 0);
    await dialog.screenshot({ path: join(values.output, "disabled.png") });
    outcome = { status: reply.status, code: reply.body.code };
  } else {
    const lite = await exported(page, selection, "lite");
    const full = await exported(page, selection, "full");
    assert.equal(lite.receipt.contentDigest, full.receipt.contentDigest);
    assert.notEqual(lite.receipt.releaseId, full.receipt.releaseId);
    const refusals = [];
    for (const kind of ["reader", "scoped"]) {
      if (tickets[kind]) refusals.push(await denied(kind, selection, lite.receipt));
    }
    if (values.draft) {
      assert.match(values.draft, /^bundle-ui-[A-Za-z0-9_-]+$/);
      const draft = await page.evaluate(async code => {
        const token = await window.agentPlatformPortal.getAccessToken();
        const headers = { Authorization: "Bearer " + token, "Content-Type": "application/json" };
        let response = await fetch("/admin/apps/" + code, { credentials: "omit", redirect: "error", headers });
        if (response.status === 404) {
          response = await fetch("/admin/apps", { method: "POST", credentials: "omit", redirect: "error", headers,
            body: JSON.stringify({ code, name: "本机版本导出空态", type: "CHAT" }) });
        }
        return { status: response.status, envelope: await response.json() };
      }, values.draft);
      assert.equal(draft.status, 200);
      assert.equal(draft.envelope.data.code, values.draft);
      assert.equal(draft.envelope.data.status, "DRAFT");
      assert.ok(!draft.envelope.data.currentVersionNo);
      const draftReads = [];
      page.on("request", request => {
        if (new URL(request.url()).pathname.includes("/bundles")) draftReads.push(request.method());
      });
      const [versions] = await Promise.all([
        responseAt(page, "GET", "/admin/apps/" + values.draft + "/versions").then(successful),
        page.goto(workspace(values.draft)),
      ]);
      assert.deepEqual(versions, []);
      await page.getByText("尚无发布版本，请先完成配置、调试与评测。", { exact: true }).waitFor();
      assert.equal(await action(page, "导出离线包").count(), 0);
      assert.deepEqual(draftReads, []);
      await page.screenshot({ path: join(values.output, "empty-draft.png") });
    }
    outcome = { version, app: values.app, candidate, publisher: session.principalId, lite, full, refusals,
      emptyDraft: values.draft || null };
  }
  const result = JSON.stringify({ browserVersion: browser.version(), ...outcome }, null, 2);
  await writeFile(join(values.output, "result.json"), result, "utf8");
  console.log(result);
} catch (error) {
  await currentPage?.screenshot({ path: join(values.output, "failure.png") }).catch(() => {});
  throw error;
} finally {
  await browser.close();
}
