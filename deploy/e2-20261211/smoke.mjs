import assert from "node:assert/strict";
import {createHash} from "node:crypto";

// 走浏览器的同源入口。签发结果只存在进程内存，输出仅包含版本、数量和业务状态。
const origin = "http://127.0.0.1:15173";
let token;
async function api(path, method="GET", body) {
  const headers = token ? {Authorization: "Bearer " + token} : {};
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const response = await fetch(origin + path, {method, headers, body: JSON.stringify(body)});
  const envelope = await response.json();
  assert(response.ok && envelope.code === "OK", method + " " + path + " " + response.status + " " + envelope.code);
  return envelope.data;
}
function rows(page) {
  const result = Array.isArray(page) ? page : page.items ?? page.records ?? page.rows;
  assert(Array.isArray(result));
  return result;
}
const session = await api("/auth/dev-token", "POST");
assert.equal(session.user.principalId, "developer-v12");
assert(session.user.roles.includes("ADMIN"));
token = session.accessToken;
assert(token);
const apps = rows(await api("/admin/apps"));
const skills = rows(await api("/admin/skills"));
const models = rows(await api("/admin/model-entries"));
assert(apps.length && skills.length && models.length);
for (const path of ["/console/", "/w/"]) {
  const r = await fetch(origin + path, {redirect:"error"});
  assert(r.ok && r.headers.get("content-type")?.includes("text/html"));
  const html = await r.text();
  const asset = html.match(/<script[^>]*src="([^"]+)"/)?.[1];
  assert(asset && (await fetch(new URL(asset, origin + path), {redirect:"error"})).ok);
}
const manifest = await (await fetch(origin + "/embed/manifest.txt")).text();
assert.match(manifest.trim(), /^assistant\.[a-f0-9]{64}\.js$/);
for (const path of ["/assistant.js", "/embed/" + manifest.trim()]) {
  const r = await fetch(origin + path, {redirect:"error"});
  assert(r.ok && r.headers.get("content-type")?.includes("javascript"));
  const hash = createHash("sha256").update(Buffer.from(await r.arrayBuffer())).digest("hex");
  assert.equal(manifest.trim(), "assistant." + hash + ".js");
}
console.log(JSON.stringify({principal:session.user.principalId, roles:session.user.roles, apps:apps.length,
  skills:skills.length, models:models.length, sdk:manifest.trim()}));

if (process.argv.includes("--stage-draft")) {
  const code = "e2_stage_build_" + Date.now();
  const draft = await api("/admin/apps", "POST", {code, name:"E2 升级隔离验收", type:"CHAT"});
  assert.equal(draft.code, code);
  const read = await api("/admin/apps/" + code);
  await api("/admin/apps/" + code, "PUT", {draftRev:read.draftRev, name:"E2 升级隔离验收·已编辑", description:"验收构建平台草稿保存与回读"});
  const updated = await api("/admin/apps/" + code);
  assert.equal(updated.name, "E2 升级隔离验收·已编辑");
  assert(updated.draftRev > read.draftRev);
  console.log(JSON.stringify({draftCreated:true, draftSaved:true, draftRev:updated.draftRev}));
}
if (process.argv.includes("--check-remote")) {
  // 条目 13 在 E2 经既有代理指向远程模型。检查前先核对条目名，避免误测模型夹具。
  assert(models.some(row => Number(row.id) === 13 && row.modelName === "deepseek-flash"));
  const result = await api("/admin/model-entries/13/test", "POST");
  assert(result.ok, "远程模型自检失败：" + (result.stage || "") + " " + (result.reason || ""));
  console.log(JSON.stringify({remoteModel:"deepseek-flash", healthy:true}));
}
