// 仅用于本机 dev-hmac + U12 fixture。批准会新增一条探针技能草稿，拒绝不得创建应用。
import assert from "node:assert/strict";
import { createHmac, randomUUID } from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";
import { client, loadEnv } from "./e2e/lib/harness.mjs";

const env = await loadEnv();
const base = "http://127.0.0.1:18080";
const app = "/v1/apps/ap-build-assistant";
function actor(sub, roles) {
  const encode = value => Buffer.from(JSON.stringify(value)).toString("base64url");
  const iat = Math.floor(Date.now() / 1000);
  const data = encode({ alg: "HS256", typ: "JWT" }) + "." + encode({
    iss: "agent-platform-v12", aud: "agent-platform", token_use: "user", tenant_id: "local-v12",
    sub, roles, attributes: { region: ["LOCAL"] }, iat, exp: iat + 900, jti: randomUUID(),
  });
  return client(data + "." + createHmac("sha256", env.AGENT_JWT_SECRET).update(data).digest("base64url"), { base });
}
const builder = actor("v01-builder", ["BUILDER", "EDITOR"]);
const admin = actor("v01-reviewer", ["ADMIN"]);
async function ok(request) {
  const result = await request;
  assert.equal(result.status, 200, String(result.code));
  return result.data;
}
async function until(read, label) {
  for (let i = 0; i < 60; i++) {
    const value = await read();
    if (value) return value;
    await sleep(1000);
  }
  throw new Error(label + " 超时");
}
for (const approved of [true, false]) {
  const { sessionId } = await ok(builder.post(app + "/sessions", {}));
  const intent = randomUUID();
  const message = approved ? "为 http://127.0.0.1:18080/admin/apps 创建技能草稿" : "请创建应用草稿";
  const { runId } = await ok(builder.post(app + "/sessions/" + sessionId + "/turns",
    { requestId: intent, inputs: { message, intent } }));
  assert.ok(runId);
  const row = await until(async () => (await ok(admin.get("/admin/approvals"))).find(r => r.runId === runId), runId);
  const plan = row.parameterSnapshot.actionPlan;
  assert.equal(plan.approvalMode, "SINGLE_STEP");
  assert.equal(plan.businessIdempotency.intent, intent);
  assert.equal(plan.target, approved ? "ap-create-skill-draft" : "ap-create-app-draft");
  assert.deepEqual(plan.diff, row.parameterSnapshot.args);
  // 只批准 fixture 生成的本机探针草稿。
  assert.match(plan.diff.code, approved ? /^ap-u12-skill-[0-9-]+$/ : /^ap-u12-app-[0-9-]+$/);
  if (approved) assert.equal(plan.diff.endpoint, base + "/admin/apps");
  const resource = "/admin/" + (approved ? "skills/" : "apps/") + plan.diff.code;
  assert.equal((await admin.get(resource)).status, 404);
  const decision = { requestId: randomUUID(), approved: true, snapshotDigest: row.snapshotDigest };
  const denied = await builder.post("/v1/runs/" + runId + "/approvals/" + row.nodeInstanceId + "/decision", decision);
  assert.equal(denied.status, 403);
  await ok(admin.post("/admin/approvals/" + runId + "/" + row.nodeInstanceId,
    { ...decision, requestId: randomUUID(), approved }));
  const final = await until(async () => {
    const run = await ok(builder.get("/admin/runs/" + runId));
    return ["SUCCEEDED", "FAILED", "CANCELLED"].includes(run.status) && run;
  }, runId);
  assert.equal(final.status, approved ? "SUCCEEDED" : "FAILED");
  const asset = await admin.get(resource);
  assert.equal(asset.status, approved ? 200 : 404);
  if (approved) assert.equal(asset.data.status, "DRAFT");
  else assert.match(JSON.stringify(final.error), /APPROVAL_REJECTED/);
  console.log(JSON.stringify({ runId, callId: row.callId, mode: plan.approvalMode, intent,
    tool: plan.target, selfApproval: denied.status, approved, result: final.status,
    resource, http: asset.status, status: approved ? asset.data.status : "APPROVAL_REJECTED" }));
}
