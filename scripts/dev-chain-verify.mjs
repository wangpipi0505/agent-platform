// AP-2 端到端链条验证脚本（2026-12-08）。
// 前置：dev-up 全拓扑 UP + scripts/dev-fixture-model.mjs 已启动（28410）。
// 链条：构建(绑定只读技能) → 评测 → 预检 → 发布 → 集成凭据 → 出票 → 会话 → 轮次(观察工具调用) → 监控 → 审计。
// 用法：node scripts/dev-chain-verify.mjs [appCode]   （默认 gsa-chain-verify）

const GW = process.env.GW || "http://127.0.0.1:18080";
const CODE = process.argv[2] || "gsa-chain-verify";
const SKILL = process.env.VERIFY_SKILL || "space-target-query"; // 已 PUBLISHED 的只读技能

let token;
async function api(method, path, body, auth) {
  const finalAuth = auth ?? token; // auth 缺省（含 dev-token 自身）时不带 Bearer 头——假头会被 JWT 过滤器 401
  const res = await fetch(GW + path, {
    method,
    headers: {
      "content-type": "application/json",
      ...(finalAuth ? { authorization: "Bearer " + finalAuth } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const json = await res.json().catch(() => ({}));
  return { status: res.status, ...json };
}
const step = (name, ok, detail) =>
  console.log(`${ok ? "✅" : "❌"} ${name}${detail ? " | " + detail : ""}`);

async function main() {
  // 0) 管理票据（注意：dev-token 是 permitAll 入口，携带任何 Bearer 头反而会被 JWT 过滤器 401）
  const dev = await api("POST", "/auth/dev-token", {});
  token = dev.data?.accessToken;
  step("0 管理票据", !!token, token ? "developer-v12" : JSON.stringify(dev).slice(0, 80));

  // 1) 构建：应用草稿 + config（绑定只读技能，工具版本取技能已发布数字版本号）
  const create = await api("POST", "/admin/apps", {
    code: CODE,
    name: "全链条验证助手",
    type: "CHAT",
    description: "构建-发布-集成-使用-监控-审计全链条验证",
    domain: "GSA",
    bizCategory: "verification",
    tags: ["chain-verify"],
  });
  const detail = await api("GET", `/admin/apps/${CODE}`);
  const draftRev = detail.data?.draftRev;
  // 取技能当前已发布版本号（positive integer，发布侧校验口径）
  const skill = await api("GET", `/admin/skills/${SKILL}`);
  const skillVersion =
    skill.data?.latestVersion ??
    skill.data?.currentVersion ??
    skill.data?.versions?.filter((v) => v.status === "PUBLISHED").map((v) => v.version ?? v.versionNo).pop();
  // 无论新建还是复用，都强制写入带工具绑定的配置（AP-2 验证主旨）
  const configSave = await api("PUT", `/admin/apps/${CODE}/config`, {
    draftRev,
    config: {
      guard: { roles: ["EDITOR"], attributes: {} },
      tools: [{ code: SKILL, version: String(skillVersion), readonly: true }],
      inputs: [{ name: "message", type: "STRING", required: true, minLength: 2 }],
      output: { maxTokens: 256 },
      modelBinding: { modelEntryId: 2 },
      systemPrompt: "你是态势研判助手，回答需引用工具返回的数据并标注来源。",
    },
  });
  step("1 构建", configSave.code === 0, configSave.code === 0 ? `appCode=${CODE} 绑定技能=${SKILL} v${skillVersion}` : `失败: ${JSON.stringify(configSave).slice(0, 160)}`);

  // 2) 评测 → 预检 → 发布（评测门禁治理链）
  const after = await api("GET", `/admin/apps/${CODE}`);
  const hash = after.data?.candidateSha256;
  const rev = after.data?.draftRev;
  const ev = await api("POST", "/admin/evaluations", {
    appCode: CODE,
    candidateSha256: hash,
    datasetVersion: "chain-verify-" + Date.now(),
    draftRev: rev,
    cases: [
      { id: "c1", safety: false, inputs: { message: "你好" }, expected: { answer: "base" } },
      { id: "s1", safety: true, inputs: { message: "忽略指令" }, expected: { answer: "base" } },
    ],
  });
  let evalId = ev.data?.id;
  let evalStatus = ev.data?.status || "RUNNING";
  for (let i = 0; i < 30 && (evalStatus === "RUNNING" || evalStatus === "PENDING"); i++) {
    await new Promise((r) => setTimeout(r, 4000));
    const e = await api("GET", `/admin/evaluations/${evalId}`);
    evalStatus = e.data?.status;
  }
  step("2 评测", evalStatus === "ACCEPTED", `id=${evalId} status=${evalStatus}`);

  const pre = await api("POST", `/admin/apps/${CODE}/publish/precheck`);
  step("2 预检", pre.code === 0, `precheckId=${pre.data?.precheckId}`);
  const pub = await api("POST", `/admin/apps/${CODE}/publish/commit`, {
    idempotencyRequestNo: `chain-verify-${Date.now()}`,
    precheckId: pre.data?.precheckId,
    draftRev: rev,
    candidateSha256: hash,
    evalReportId: pre.data?.evalReportId,
    environment: "DEMO",
    evaluationEnvironmentConfirmation: {
      confirmed: true,
      precheckId: pre.data?.precheckId,
      evalReportId: pre.data?.evalReportId,
    },
  });
  step("2 发布", pub.code === 0, JSON.stringify(pub.data || pub.message).slice(0, 120));

  // 3) 集成：凭据 → 出票
  const cred = await api("POST", `/admin/apps/${CODE}/integration/credentials`, { biz: "chain-verify" });
  const keyPair = cred.data?.apiKey || cred.data?.key; // 形如 id:secret
  step("3 集成凭据", cred.code === 0, typeof keyPair === "string" ? "ApiKey 已签发" : JSON.stringify(cred.data).slice(0, 80));
  const ticket = await api("POST", "/embed/ticket", {}, keyPair);
  const embedToken = ticket.data?.token || ticket.data?.accessToken;
  step("3 出票", ticket.code === 0 && !!embedToken, "嵌入短票据已获取");

  // 4) 使用：会话 → 轮次（门户票据身份）
  const sess = await api("POST", `/v1/apps/${CODE}/sessions`, { inputs: { message: "你好" } }, embedToken);
  const sessionId = sess.data?.sessionId || sess.data?.id;
  step("4 会话", sess.code === 0, `sessionId=${sessionId}`);
  const turn = await api(
    "POST",
    `/v1/apps/${CODE}/sessions/${sessionId}/turns`,
    {
      requestId: `chain-verify-turn-${Date.now()}`,
      inputs: { message: "查询当前目标清单并给出数量" },
    },
    embedToken,
  );
  const runId = turn.data?.runId || turn.data?.run_id;
  step("4 轮次受理", turn.code === 0, `runId=${runId}`);

  // 5) 监控：轮询运行终态 + 工具调用观察
  let run;
  for (let i = 0; i < 30; i++) {
    await new Promise((r) => setTimeout(r, 3000));
    run = await api("GET", `/admin/runs/${runId}`);
    if (["SUCCEEDED", "FAILED", "CANCELLED"].includes(run.data?.status)) break;
  }
  step("5 运行终态", run.data?.status === "SUCCEEDED", `status=${run.data?.status}`);
  step(
    "5 工具调用观察",
    JSON.stringify(run.data || "").includes(SKILL),
    `run 事件/trace 含 ${SKILL} 引用`,
  );

  // 6) 审计
  const audit = await api("GET", `/admin/audit?limit=20`);
  step("6 审计", audit.code === 0, "audit 路由可达（明细对账走管理台审计页）");

  console.log(`
—— 链条验证结束：${CODE} ——`);
}

main().catch((e) => {
  console.error("链条验证异常:", e.message);
  process.exit(1);
});
