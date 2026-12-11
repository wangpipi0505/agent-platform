// 本地 OpenAI 兼容 canned 模型服务（AP-2 端到端验证用，2026-12-08；U12 场景路由增强，2026-12-10）。
// 提供 provider smoke_model_ac2a778bae（baseUrl http://127.0.0.1:28410/v1）所需响应：
//  - 请求带 tools → 第一轮按「最后一条用户消息」关键词路由选择工具：
//      * U12 路由表（见 ROUTES）：命中关键词 → 调用对应内置工具并给出确定性参数
//        （写技能参数带时间戳后缀，保证真实创建唯一草稿）；
//      * 「起步/接入」类引导问题 → 不调工具，直接给出分步指引文案（内容与内置 GUIDE
//        guide-skill-wizard 同源，用于 U12-02 引导对话取证）；
//      * 未命中任何关键词 → 沿用既有行为（调用第一个工具，参数按其 inputSchema 合成合法值），
//        保证 U01/U17 等既有用法零变化。
//  - 历史已有 role=tool → 第二轮返回总结文本（内嵌工具结果片段，证明结果回填）
//  - 无 tools → 固定应答 "base"（SSE 流式与非流式都支持）
// 用法：node scripts/dev-fixture-model.mjs   （PORT 可覆盖，默认 28410）
// FIXTURE_DELAY_MS：/chat/completions 应答前注入的延迟毫秒数（U01-01 慢模型取证用，
// 例：FIXTURE_DELAY_MS=2500 模拟真模型 >2s 响应；不影响 /models）。
// FIXTURE_GUIDANCE=0 关闭 U12 引导/路由（退回第一工具行为）。
// FIXTURE_GATEWAY 覆盖 U12 写技能参数中的网关地址（默认 http://127.0.0.1:18080）。
import http from "node:http";
import {route as sgvRoute, summary as sgvSummary} from "./sgv-fixture.mjs";

const port = Number(process.env.PORT || 28410);
const CONTENT = process.env.FIXTURE_CONTENT || "base";
const DELAY_MS = Math.max(0, Number(process.env.FIXTURE_DELAY_MS || 0));
const GUIDANCE_ON = process.env.FIXTURE_GUIDANCE !== "0";
const GW = process.env.FIXTURE_GATEWAY || "http://127.0.0.1:18080";
const NL = "\n";

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// 按技能 inputSchema 合成可通过校验的最小参数（2026-12-08 AP-2 闭环修正：
// 固定 {keyword,page} 不符 space-target-query 的 {body:{...}} 嵌套 Schema，执行被 PARAM_ERROR 拒绝）。
function sampleFromSchema(schema, depth = 0) {
  if (!schema || typeof schema !== "object" || depth > 4) return null;
  if (schema.type === "object" || schema.properties) {
    const props = schema.properties || {};
    const out = {};
    const keys = Array.isArray(schema.required) && schema.required.length > 0 ? schema.required : Object.keys(props);
    for (const key of keys) if (props[key]) out[key] = sampleFromSchema(props[key], depth + 1);
    return out;
  }
  if (schema.type === "array") return [];
  if (schema.type === "integer" || schema.type === "number")
    return typeof schema.minimum === "number" ? schema.minimum : 10;
  if (schema.type === "boolean") return true;
  return "";
}

// —— U12 场景路由（确定性 canned 取证用；顺序即优先级，先专后泛）——
const stamp = () => {
  const d = new Date();
  const p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`;
};

const GUIDANCE_TEXT = [
  "把业务 API 接入平台，推荐按以下四步走（来源：内置构建指南 guide-skill-wizard 与 guide-publish-gate）：",
  "1. 首选「一站式快速构建向导」：打开智能体管理页（/apps），点页头「快速构建」，按 连接→选能力→配置→评测→发布 五步完成，向导会自动生成技能草稿与应用配置；",
  "2. 手工登记走「技能库」（/skills）→新建技能，按六维契约填写：端点与方法、入参 Schema（path 参数必须 required 且为标量）、执行语义（只读与副作用互斥，写操作需声明确认角色）、守卫（角色+授权范围）、错误语义；副作用技能必须声明意图字段 businessIntentInput；",
  "3. 发布走双门禁：受控调试连接测试（真实 DEBUG 调用成功）+ 选型验收（命中率≥0.8）；",
  "4. 应用编排：在工作区绑定模型与工具（模型需 tools 能力），评测（安全用例仅 EXACT/SCHEMA 断言）→预检→提交发布。",
  "过程中遇到拒绝码可以继续问我排障（参考 guide-troubleshooting）；需要我代办建草稿/发起预检/连接测试时直接说。",
].join("\n");

// 参数为函数时每次调用生成（写技能带时间戳后缀，真实创建唯一草稿/应用）。
const ROUTES = [
  { pattern: /起步|怎么接|如何接|怎么开始|从哪|接入.*流程|接入.*步骤/,
    reply: GUIDANCE_TEXT, note: "u12-02 引导对话" },
  { pattern: /发起.*预检|跑.*预检|触发.*预检|执行.*预检/,
    tool: "ap-run-precheck",
    args: () => ({ intent: `U12 对话发起发布预检 ${stamp()}`, code: "ap-build-assistant" }) },
  { pattern: /创建.*技能草稿|新建.*技能草稿|技能草稿/,
    tool: "ap-create-skill-draft",
    args: () => ({
      intent: `U12 对话发起创建技能草稿 ${stamp()}`,
      code: `ap-u12-skill-${stamp()}`,
      name: "U12 对话探针草稿（可删除）",
      description: "内置构建助手对话发起创建的演示草稿，验证审批链后可删除",
      type: "HTTP",
      endpoint: GW + "/admin/apps",
      httpMethod: "GET",
      execution: { readonly: true, sideEffect: false, idempotent: true, cancellable: false },
      guard: { roles: ["BUILDER"], attributes: { region: [] } },
      inputSchema: { type: "object", properties: {}, required: [] },
      outputSchema: { type: "object" },
    }) },
  // —— U12 指南选型（走查 10 号 S2 解除②：GUIDE 发布门禁选型验收用例；置于工具路由前，指南类问题优先命中）——
  { pattern: /登记成.*技能|六维契约|技能注册指南/,
    tool: "guide-skill-wizard",
    args: {} },
  { pattern: /绑定工具技能|卡片墙|应用编排指南/,
    tool: "guide-app-orchestration",
    args: {} },
  { pattern: /发布门禁需要哪些证据|评测断言.*七种模式|评测与发布门禁指南/,
    tool: "guide-publish-gate",
    args: {} },
  { pattern: /报 403 该怎么排查|审批被拒或自批被拒|故障排查指南/,
    tool: "guide-troubleshooting",
    args: {} },
  { pattern: /创建.*应用草稿|新建.*应用草稿|应用草稿/,
    tool: "ap-create-app-draft",
    args: () => ({
      intent: `U12 对话发起创建应用草稿 ${stamp()}`,
      code: `ap-u12-app-${stamp()}`,
      name: "U12 对话探针应用（可删除）",
      type: "CHAT",
      description: "内置构建助手对话发起创建的演示应用草稿，验证审批链后可删除",
    }) },
  { pattern: /连接测试/,
    tool: "ap-run-connection-test",
    args: () => ({
      intent: `U12 对话发起连接测试 ${stamp()}`,
      // 带凭据技能的连接测试要求 ADMIN，使用无凭据健康探针。
      code: "ap-build-health-probe",
      version: 1,
      body: { requestId: `u12-live-conn-${stamp()}`, inputs: {} },
    }) },
  { pattern: /预检|checklist|为什么没过|门禁/,
    tool: "ap-get-skill-precheck",
    args: { code: "ap-list-apps" } },
  { pattern: /评测|报告|通过率/,
    tool: "ap-get-evaluation-report", args: {} },
  { pattern: /待办|待确认|确认中心/,
    tool: "ap-get-confirmation-counts", args: {} },
  { pattern: /有哪些应用|应用列表|应用清单|有多少应用/,
    tool: "ap-list-apps", args: {} },
];

function routeTurn(messages, toolDefs) {
  const lastUser = [...messages].reverse().find((m) => m.role === "user");
  const text = String(lastUser?.content ?? "");
  if (!GUIDANCE_ON) return null;
  // V07 仅在本轮明确提供 UM 工具时路由。缺编号、缺拒绝理由或未授权时不回退到写工具。
  const available = new Set(toolDefs.map(t => t?.function?.name));
  if ([...available].some(name => name?.startsWith("sgv-"))) return sgvRoute(text, available);
  if ([...available].some(name => name?.startsWith("um-"))) {
    const decision = text.match(/(批准|拒绝|驳回)审批单\s*#?\s*(\d+)(?:[，,]\s*(?:理由[：:]\s*)?([^"\n}]+))?/);
    let name, args = {};
    if (decision) {
      const approve = decision[1] === "批准";
      const opinion = decision[3]?.trim() || (approve ? "同意" : "");
      const approvalId = Number(decision[2]);
      if (!Number.isSafeInteger(approvalId) || approvalId < 1 || !opinion)
        return { reply: "请提供审批单编号及审批意见。" };
      name = approve ? "um-approve" : "um-reject";
      args = { approvalId, body: { approveOpinion: opinion } };
    } else if (/待审批|待我审批|审批列表|审批待办/.test(text)) name = "um-list-approvals";
    else if (/接入密钥|密钥列表|密钥目录/.test(text)) name = "um-list-keys";
    else if (/用户列表|用户目录|多少用户/.test(text)) name = "um-list-users";
    if (!available.has(name)) return { reply: "请明确要查询的目录或有权限处理的审批单。" };
    return { call: { id: "call_um_" + Date.now(), type: "function",
      function: { name, arguments: JSON.stringify(args) } } };
  }
  for (const route of ROUTES) {
    if (!route.pattern.test(text)) continue;
    if (route.reply) return { reply: route.reply, note: route.note };
    const def = toolDefs.find((t) => t?.function?.name === route.tool) ?? toolDefs[0];
    return {
      call: {
        id: "call_u12_" + Date.now(),
        type: "function",
        function: {
          name: def.function.name,
          arguments: JSON.stringify(typeof route.args === "function" ? route.args() : route.args),
        },
      },
      note: route.note + " → " + def.function.name,
    };
  }
  return null; // 未命中 → 调用方回退第一工具行为
}

function sendJson(res, status, value) {
  const body = Buffer.from(JSON.stringify(value));
  res.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "content-length": body.length,
  });
  res.end(body);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", reject);
  });
}

const server = http.createServer(async (req, res) => {
  const url = req.url || "/";
  if (url.endsWith("/models")) {
    return sendJson(res, 200, {
      object: "list",
      data: [{ id: "smoke-fixture", object: "model" }],
    });
  }
  if (url.endsWith("/chat/completions")) {
    const raw = await readBody(req);
    if (DELAY_MS > 0) await delay(DELAY_MS); // U01-01：注入慢模型延迟（≥2s 误判窗口复现用），读完请求体后再延迟
    let stream = false, includeUsage = false;
    let hasToolResult = false;
    let toolDefs = [];
    let messages = [];
    try {
      const parsed = JSON.parse(raw || "{}");
      stream = parsed.stream === true;
      includeUsage = parsed.stream_options?.include_usage === true;
      messages = Array.isArray(parsed.messages) ? parsed.messages : [];
      hasToolResult = messages.some((m) => m.role === "tool");
      toolDefs = Array.isArray(parsed.tools) ? parsed.tools : [];
    } catch {
      // canned 服务宽容解析
    }
    const created = Math.floor(Date.now() / 1000);
    const id = "canned-" + Date.now();
    // 仅为本地契约测试提供确定性计数，沿用非流式夹具口径，不代表真实模型计费。
    const usage = text => ({ prompt_tokens: 10, completion_tokens: text.length, total_tokens: 10 + text.length });
    function finishStream(text) {
      if (includeUsage) {
        const tail = { id, object: "chat.completion.chunk", created, model: "smoke-fixture", choices: [], usage: usage(text) };
        res.write("data: " + JSON.stringify(tail) + NL + NL);
      }
      res.end("data: [DONE]" + NL + NL);
    }

    // 第一轮：有工具定义且尚无工具结果 → 按 U12 路由（未命中回退第一工具）
    if (toolDefs.length > 0 && !hasToolResult) {
      const routed = routeTurn(messages, toolDefs);
      if (routed?.reply) {
        if (stream) {
          res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8", connection: "keep-alive" });
          const frame = (delta, finish) =>
            "data: " +
            JSON.stringify({ id, object: "chat.completion.chunk", created, model: "smoke-fixture", choices: [{ index: 0, delta, finish_reason: finish ?? null }] }) +
            NL + NL;
          res.write(frame({ role: "assistant" }));
          res.write(frame({ content: routed.reply }));
          res.write(frame({}, "stop"));
          finishStream(routed.reply);
          return;
        }
        return sendJson(res, 200, {
          id, object: "chat.completion", created, model: "smoke-fixture",
          choices: [{ index: 0, message: { role: "assistant", content: routed.reply }, finish_reason: "stop" }],
          usage: usage(routed.reply),
        });
      }
      const callArgs = routed?.call ?? {
        id: "call_ap2_" + Date.now(),
        type: "function",
        function: {
          name: toolDefs[0]?.function?.name || "unknown",
          arguments: JSON.stringify(sampleFromSchema(toolDefs[0]?.function?.parameters) ?? {}),
        },
      };
      if (stream) {
        res.writeHead(200, {
          "content-type": "text/event-stream; charset=utf-8",
          connection: "keep-alive",
        });
        const frame = (delta, finish) =>
          "data: " +
          JSON.stringify({
            id,
            object: "chat.completion.chunk",
            created,
            model: "smoke-fixture",
            choices: [{ index: 0, delta, finish_reason: finish ?? null }],
          }) +
          NL +
          NL;
        res.write(frame({ role: "assistant", tool_calls: [callArgs] }));
        res.write(frame({}, "tool_calls"));
        finishStream(callArgs.function.arguments);
        return;
      }
      return sendJson(res, 200, {
        id,
        object: "chat.completion",
        created,
        model: "smoke-fixture",
        choices: [
          {
            index: 0,
            message: {
              role: "assistant",
              content: null,
              tool_calls: [callArgs],
            },
            finish_reason: "tool_calls",
          },
        ],
        usage: usage(callArgs.function.arguments),
      });
    }

    // 第二轮或纯对话：文本应答（有工具结果时内嵌片段，作为"结果回填+第二轮总结"的证据）
    let reply = CONTENT;
    const lastToolMsg = [...messages].reverse().find((m) => m.role === "tool");
    if (lastToolMsg) {
      const snippet = String(lastToolMsg.content ?? "").replace(/\s+/g, " ").trim().slice(0, 200);
      reply = `已收到工具执行结果并完成汇总（fixture 第二轮总结）：${snippet}`;
      // UM 回答只取已验证的业务字段，不能把执行信封的前 200 字当成业务结果。
      let result;
      try { result = JSON.parse(lastToolMsg.content); } catch { /* 其他工具沿用文本摘要 */ }
      const skill = result?.owner?.skillCode;
      if (skill?.startsWith("sgv-")) reply = sgvSummary(skill, result);
      if (skill?.startsWith("um-")) {
        const data = result.structured;
        reply = "用户管理系统调用未成功，请核对权限和审批状态。";
        if (result.status === "SUCCEEDED" && data?.code === 200) {
          const labels = {
            "um-list-approvals": "审批账号可见的待审批",
            "um-list-users": "用户管理账号可见的用户",
            "um-list-keys": "管理员可见的接入密钥",
          };
          if (labels[skill] && Number.isSafeInteger(data.total) && data.total >= 0)
            reply = labels[skill] + " " + data.total + " 条。";
          if (skill === "um-approve") reply = "用户管理系统已批准该审批单。";
          if (skill === "um-reject") reply = "用户管理系统已驳回该审批单。";
        }
      }
    }
    if (stream) {
      res.writeHead(200, {
        "content-type": "text/event-stream; charset=utf-8",
        connection: "keep-alive",
      });
      const frame = (delta, finish) =>
        "data: " +
        JSON.stringify({
          id,
          object: "chat.completion.chunk",
          created,
          model: "smoke-fixture",
          choices: [{ index: 0, delta, finish_reason: finish ?? null }],
        }) +
        NL +
        NL;
      res.write(frame({ role: "assistant" }));
      res.write(frame({ content: reply }));
      res.write(frame({}, "stop"));
      finishStream(reply);
      return;
    }
    return sendJson(res, 200, {
      id,
      object: "chat.completion",
      created,
      model: "smoke-fixture",
      choices: [
        { index: 0, message: { role: "assistant", content: reply }, finish_reason: "stop" },
      ],
      usage: usage(reply),
    });
  }
  sendJson(res, 404, { error: { message: "unknown path " + url } });
});

server.listen(port, "127.0.0.1", () => {
  console.log(
    `fixture model listening on http://127.0.0.1:${server.address().port}/v1 (content="${CONTENT}"${DELAY_MS > 0 ? `, delay=${DELAY_MS}ms` : ""}${GUIDANCE_ON ? ", u12-routes=on" : ""})`,
  );
});
