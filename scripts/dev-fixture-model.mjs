// 本地 OpenAI 兼容 canned 模型服务（AP-2 端到端验证用，2026-12-08）。
// 提供 provider smoke_model_ac2a778bae（baseUrl http://127.0.0.1:28410/v1）所需响应：
//  - 请求带 tools → 第一轮返回 tool_calls（调用第一个工具，参数按其 inputSchema 合成合法值）
//  - 历史已有 role=tool → 第二轮返回总结文本（内嵌工具结果片段，证明结果回填）
//  - 无 tools → 固定应答 "base"（SSE 流式与非流式都支持）
// 用法：node scripts/dev-fixture-model.mjs   （PORT 可覆盖，默认 28410）
// FIXTURE_DELAY_MS：/chat/completions 应答前注入的延迟毫秒数（U01-01 慢模型取证用，
// 例：FIXTURE_DELAY_MS=2500 模拟真模型 >2s 响应；不影响 /models）。
import http from "node:http";

const port = Number(process.env.PORT || 28410);
const CONTENT = process.env.FIXTURE_CONTENT || "base";
const DELAY_MS = Math.max(0, Number(process.env.FIXTURE_DELAY_MS || 0));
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
    let stream = false;
    let hasToolResult = false;
    let toolDefs = [];
    let messages = [];
    try {
      const parsed = JSON.parse(raw || "{}");
      stream = parsed.stream === true;
      messages = Array.isArray(parsed.messages) ? parsed.messages : [];
      hasToolResult = messages.some((m) => m.role === "tool");
      toolDefs = Array.isArray(parsed.tools) ? parsed.tools : [];
    } catch {
      // canned 服务宽容解析
    }
    const created = Math.floor(Date.now() / 1000);
    const id = "canned-" + Date.now();

    // 第一轮：有工具定义且尚无工具结果 → 返回 tool_calls（调用第一个工具）
    if (toolDefs.length > 0 && !hasToolResult) {
      const name = toolDefs[0]?.function?.name || "unknown";
      const sampleArgs = sampleFromSchema(toolDefs[0]?.function?.parameters);
      const callArgs = {
        id: "call_ap2_" + Date.now(),
        type: "function",
        function: { name, arguments: JSON.stringify(sampleArgs ?? {}) },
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
        res.write("data: [DONE]" + NL);
        res.end();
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
      });
    }

    // 第二轮或纯对话：文本应答（有工具结果时内嵌片段，作为"结果回填+第二轮总结"的证据）
    let reply = CONTENT;
    const lastToolMsg = [...messages].reverse().find((m) => m.role === "tool");
    if (lastToolMsg) {
      const snippet = String(lastToolMsg.content ?? "").replace(/\s+/g, " ").trim().slice(0, 200);
      reply = `已收到工具执行结果并完成汇总（fixture 第二轮总结）：${snippet}`;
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
      res.write("data: [DONE]" + NL);
      res.end();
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
      usage: {
        prompt_tokens: 10,
        completion_tokens: reply.length,
        total_tokens: 10 + reply.length,
      },
    });
  }
  sendJson(res, 404, { error: { message: "unknown path " + url } });
});

server.listen(port, "127.0.0.1", () => {
  console.log(
    `fixture model listening on http://127.0.0.1:${port}/v1 (content="${CONTENT}"${DELAY_MS > 0 ? `, delay=${DELAY_MS}ms` : ""})`,
  );
});
