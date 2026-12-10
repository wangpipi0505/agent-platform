/**
 * U04 一站式快速构建向导的纯逻辑层。
 *
 * 只做前端编排的形状转换与本地预校验，全部消费既有 API（preview/create/
 * connection-test/acceptance/publish/apps/config/评测/凭据），零后端改动。
 * 提交载荷与既有 API 逐字段一致：④复用 shared/openapi-import.ts 的
 * buildOpenApiImport（保存门校验唯一口径），本模块不复制第二份校验。
 *
 * P3 三律：AI 生成物（系统提示词草稿）一律先入可编辑预览，人工确认后才保存。
 * 凭证红线：签发响应（secretOnce/apiKeyOnce）只进运行时内存，绝不写入本模块
 * 的向导草稿值（草稿会持久化到 localStorage）。
 */
import { newOperationForm, type OpenApiOperation, type OperationForm } from "./openapi-import";

/** ④创建成功的技能草稿（import-openapi create 返回的最小回显）。 */
export interface CreatedDraft {
  code: string;
  name: string;
  version: number;
  status: string;
}

export interface SkeletonCase {
  skillCode: string;
  skillName: string;
  version: number;
  /** 合成兜底（F07）：不可合成时跳过该用例并标注「需人工补用例」，不阻断发布链。 */
  skipped: boolean;
  skipReason: string;
  /** 由 inputSchema 合成的合法入参（展示与排查用；运行时入参由模型生成）。 */
  synthesizedArgs: Record<string, unknown> | null;
  /** 用户问法（附带参数示例，帮助模型正确选参与传参）。 */
  question: string;
  assertion: "SCHEMA";
  /** outputSchema 原文（缺失或非对象时用例跳过）。 */
  expectedSchema: unknown;
}

export interface QuickBuildValue {
  /** ① OpenAPI 文档文本与 baseUrl。 */
  document: string;
  baseUrl: string;
  /** preview 返回的文档指纹（④后续接按此关联回显已建草稿；mock 可能为空）。 */
  documentSha256: string;
  /** ② 勾选的 operationId。 */
  selectedOps: string[];
  /** ③ 每操作一张契约卡（OperationForm，与 openapi-import 同形）。 */
  forms: OperationForm[];
  /** ④ 创建结果。 */
  createdDrafts: CreatedDraft[];
  /** ⑥ 应用配置。 */
  app: { code: string; name: string; description: string };
  modelEntryId: string;
  /** 可选粘贴的业务说明（软件说明文档摘录），参与提示词生成。 */
  businessNotes: string;
  /** 提示词落位：内联系统提示词（默认）或发布为模板。 */
  promptScope: "INLINE" | "TEMPLATE";
  promptContent: string;
  promptName: string;
  promptTemplateCode: string;
  /** 生成来源留痕（说明文本 + 技能清单），随草稿备注保存展示。 */
  promptProvenance: string;
  /** ⑥技能绑定（默认全部新技能精确版本，可去勾）。 */
  boundSkills: { code: string; version: number }[];
  /** ⑦ 评测骨架与数据集版本。 */
  datasetVersion: string;
  skeleton: SkeletonCase[];
  /** ⑧ 集成凭据签发参数。 */
  credentialBiz: string;
  allowedOriginsText: string;
}

export function emptyQuickBuildValue(): QuickBuildValue {
  return {
    document: "",
    baseUrl: "",
    documentSha256: "",
    selectedOps: [],
    forms: [],
    createdDrafts: [],
    app: { code: "", name: "", description: "" },
    modelEntryId: "",
    businessNotes: "",
    promptScope: "INLINE",
    promptContent: "",
    promptName: "",
    promptTemplateCode: "",
    promptProvenance: "",
    boundSkills: [],
    datasetVersion: "",
    skeleton: [],
    credentialBiz: "",
    allowedOriginsText: "",
  };
}

/** 八步定义（卡面 §2 ①–⑧）。 */
export const WIZARD_STEPS = [
  { key: "document", title: "提供接口文档" },
  { key: "operations", title: "勾选操作" },
  { key: "contracts", title: "补契约" },
  { key: "drafts", title: "创建技能草稿" },
  { key: "acceptance", title: "技能验收" },
  { key: "app", title: "应用配置" },
  { key: "release", title: "评测与发布" },
  { key: "embed", title: "嵌入片段" },
];

/** operationId → 合法技能编码（小写字母开头，小写字母/数字/下划线，2–64 位）。 */
export function deriveSkillCode(operationId: string): string {
  const sanitized = operationId
    .replace(/[^A-Za-z0-9_]/g, "_")
    .replace(/([a-z0-9])([A-Z])/g, "$1_$2")
    .toLowerCase()
    .replace(/_+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 64);
  const fixed = /^[a-z]/.test(sanitized) ? sanitized : `op_${sanitized}`;
  return fixed.length >= 2 ? fixed : `${fixed}_skill`.slice(0, 64);
}

/** operationId → 展示名（分词转自然分隔；文档多为英文，保留原词，人工可改）。 */
export function humanizeOperationId(operationId: string): string {
  const words = operationId
    .replace(/[_-]+/g, " ")
    .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
    .split(/\s+/)
    .filter(Boolean)
    .map((word) => word.toLowerCase());
  if (!words.length) return operationId;
  const head = words[0];
  const verbs: Record<string, string> = {
    get: "查询", list: "查询列表", read: "读取", fetch: "获取", search: "检索",
    create: "创建", add: "新增", post: "提交", update: "更新", set: "设置",
    delete: "删除", remove: "移除", cancel: "取消",
  };
  if (verbs[head]) return `${verbs[head]}${words.slice(1).join(" ")}`;
  return words.map((word) => word.charAt(0).toUpperCase() + word.slice(1)).join(" ");
}

const SYNTH_HINT = "需人工补用例";

/**
 * 由 inputSchema 合成一个合法入参样例。
 * 合成兜底（F07）：binary（format byte/binary、contentEncoding base64、type string+format
 * 二进制）与超过深度限制的必填枚举链等不可合成场景抛 SkipSynthesis，由调用方跳过用例。
 */
export class SkipSynthesis extends Error {}

export function synthesizeValue(schema: unknown, depth = 0): unknown {
  if (depth > 4) throw new SkipSynthesis("嵌套超过 4 层，无法可靠合成");
  if (!schema || typeof schema !== "object") return "示例值";
  const node = schema as Record<string, any>;
  if (Array.isArray(node.type)) node.type = node.type.find((t: string) => t !== "null") ?? node.type[0];
  if (node.example !== undefined && node.example !== null) return structuredClone(node.example);
  if (node.default !== undefined && node.default !== null) return structuredClone(node.default);
  if (Array.isArray(node.enum) && node.enum.length) return structuredClone(node.enum[0]);
  if (node.const !== undefined) return structuredClone(node.const);
  if (node.$ref) throw new SkipSynthesis("存在未解析的 $ref 引用");
  const type = node.type ?? (node.properties ? "object" : node.items ? "array" : "string");
  if (type === "object") {
    const out: Record<string, unknown> = {};
    const props = (node.properties ?? {}) as Record<string, unknown>;
    const required: string[] = Array.isArray(node.required) ? node.required : [];
    const names = required.length ? required : Object.keys(props);
    if (!names.length && Object.keys(props).length === 0) return {};
    for (const name of names) {
      if (!(name in props)) throw new SkipSynthesis(`必填字段 ${name} 缺少参数定义`);
      out[name] = synthesizeValue(props[name], depth + 1);
    }
    return out;
  }
  if (type === "array") {
    if ((node.minItems ?? 0) > 1) throw new SkipSynthesis("数组最少元素数大于 1，样例不满足 minItems");
    return [synthesizeValue(node.items ?? { type: "string" }, depth + 1)];
  }
  if (type === "integer" || type === "number") {
    const minimum = typeof node.minimum === "number" ? node.minimum : 1;
    return minimum;
  }
  if (type === "boolean") return true;
  // string：二进制形态不可合成（fixture 无法产出合法文件字节）。
  const format = String(node.format ?? "");
  if (["binary", "base64", "byte", "file"].includes(format) || node.contentEncoding === "base64")
    throw new SkipSynthesis("二进制/文件参数无法自动合成");
  if (node.maxLength !== undefined && node.maxLength < 4) throw new SkipSynthesis("字符串最大长度过小");
  if (format === "date-time") return new Date(0).toISOString();
  if (format === "date") return "1970-01-01";
  if (format === "uuid") return "00000000-0000-4000-8000-000000000000";
  if (format === "email") return "example@example.com";
  return "示例文本";
}

/** readonly 预填规则（卡面②）：GET→readonly=true；非 GET→sideEffect=true 并提示走审批确认链。 */
export function prefillOperationForm(operation: OpenApiOperation): { form: OperationForm; writeApproval: boolean } {
  const form = newOperationForm(operation);
  const isRead = operation.method.toUpperCase() === "GET";
  const summary = typeof (operation as any).summary === "string" ? (operation as any).summary.trim() : "";
  const pretty = summary || humanizeOperationId(operation.operationId);
  form.code = deriveSkillCode(operation.operationId);
  form.name = pretty;
  form.capability = summary
    ? `${summary}（${operation.method} ${operation.path}）`
    : isRead
      ? `查询 ${operation.method} ${operation.path} 返回的业务结果`
      : `执行 ${operation.method} ${operation.path} 完成对应业务操作`;
  form.applicable = "接口可用、调用方具备授权且参数合法时";
  form.excluded = isRead ? "不适用于数据修改或删除" : "不适用于纯查询类需求";
  const properties = (operation.inputSchema?.properties ?? {}) as Record<string, unknown>;
  const firstParam = Object.keys(properties)[0];
  form.example = firstParam
    ? `${firstParam}=${safeExample(properties[firstParam])}`
    : "无必填参数，直接调用";
  form.execution = isRead
    ? { readonly: true, sideEffect: false, idempotent: true, cancellable: false }
    : { readonly: false, sideEffect: true, idempotent: false, cancellable: false };
  // guard.roles 默认空=按平台缺省（卡面③）；守卫属性逐个顶层输入参数登记（保存门要求：
  // 查询技能必须声明守卫属性），静态收窄留空=使用该身份的全部已授权值。
  // 无输入参数的操作没有可守卫的参数维度，回退为声明 EDITOR 角色守卫
  // （空守卫=默认拒绝，保存门不放行），人工可在③修改。
  form.roles = "";
  form.attributes = Object.keys(properties).map((name) => ({ name, values: "" }));
  if (!form.attributes.length) form.roles = "EDITOR";
  form.confirmRoles = isRead ? "" : "ADMIN";
  form.timeoutMs = 30000;
  form.summaryTemplate = isRead ? `已完成${summary ? summary : "查询"}，结果如下` : `已执行${summary || "操作"}并返回结果`;
  form.structuredPath = "$";
  form.fileRefPaths = "";
  // errorSemantics 默认合成一条通用业务错误映射，可改（卡面③）。
  form.errors = [{ code: "BIZ_ERROR", message: "业务处理失败，请按返回说明排查或联系接口提供方", retryable: false }];
  form.errorsConfirmed = true;
  return { form, writeApproval: !isRead };
}

function safeExample(schema: unknown): string {
  try {
    const value = synthesizeValue(schema);
    return typeof value === "string" ? value : JSON.stringify(value);
  } catch {
    return "示例值";
  }
}

/**
 * ⑦评测骨架：每技能 1 正例。
 * 运行时入参由模型生成；这里按 inputSchema 合成合法入参验证「可合成性」，并把参数示例
 * 附带进问法帮助模型选参；outputSchema 以 SCHEMA 断言绑定。不可合成→跳过并标注，不阻断。
 */
export function buildEvalSkeleton(
  drafts: CreatedDraft[],
  forms: OperationForm[],
  operations: OpenApiOperation[],
): SkeletonCase[] {
  return drafts.map((draft) => {
    const form = forms.find((item) => item.code === draft.code);
    const operation = operations.find((item) => item.operationId === form?.operationId);
    const inputSchema = operation?.inputSchema;
    const outputSchema = operation?.outputSchema;
    let synthesizedArgs: Record<string, unknown> | null = null;
    let skipReason = "";
    if (inputSchema && typeof inputSchema === "object") {
      try {
        const value = synthesizeValue(inputSchema);
        synthesizedArgs = typeof value === "object" && value !== null && !Array.isArray(value)
          ? (value as Record<string, unknown>)
          : { value };
      } catch (e) {
        skipReason = e instanceof SkipSynthesis ? `${SYNTH_HINT}：${e.message}` : `${SYNTH_HINT}：入参无法自动合成`;
      }
    }
    const argsText = synthesizedArgs ? Object.entries(synthesizedArgs).map(([k, v]) => `${k}=${String(v)}`).join("，") : "";
    const question = `请${form?.name || draft.name}${argsText ? `（${argsText}）` : ""}`;
    const schemaUsable = !!outputSchema && typeof outputSchema === "object" && !Array.isArray(outputSchema);
    if (!schemaUsable && !skipReason) skipReason = `${SYNTH_HINT}：文档未提供可绑定的 outputSchema`;
    return {
      skillCode: draft.code,
      skillName: draft.name,
      version: draft.version,
      skipped: !schemaUsable || !!skipReason,
      skipReason,
      synthesizedArgs,
      question,
      assertion: "SCHEMA",
      expectedSchema: schemaUsable ? outputSchema : null,
    };
  });
}

/** ⑦自动生成的评测用例（POST /admin/evaluations 的 cases 载荷，形状与既有 API 一致）。 */
export function buildEvalCases(skeleton: SkeletonCase[]): Array<Record<string, unknown>> {
  return skeleton
    .filter((item) => !item.skipped)
    .map((item) => ({
      inputs: { message: item.question },
      expected: item.expectedSchema,
      assertion: "SCHEMA" as const,
    }));
}

/** ⑥生成来源说明：汇总已绑技能职责清单 + 用户可选业务说明（复用初稿生成链路的入参）。 */
export function buildPromptDescription(
  drafts: CreatedDraft[],
  forms: OperationForm[],
  businessNotes: string,
): string {
  const duties = drafts.map((draft) => {
    const form = forms.find((item) => item.code === draft.code);
    return `- ${form?.name || draft.name}（${draft.code}）：${form?.capability || "见技能契约"}`;
  });
  const notes = businessNotes.trim();
  return [
    "为一个智能体助手撰写系统提示词。该助手可以调用以下技能：",
    ...duties,
    notes ? `\n业务背景说明：\n${notes}` : "",
    "\n要求：明确助手的目标、何时调用哪个技能、调用前需要向用户确认的信息、信息不足时如何追问，以及结果如何呈现。直接输出提示词正文。",
  ]
    .filter((line) => line !== "")
    .join("\n");
}

export interface EmbedContext {
  appCode: string;
  /** 已签发凭据 id（未签发时留占位符）。 */
  credentialId?: string;
  allowedOrigins: string[];
  /** 平台网关地址（浏览器同源部署时可留相对说明）。 */
  platformBase?: string;
  /** 宿主后端出票代理地址。 */
  hostBackendBase?: string;
}

function originList(origins: string[]): string {
  return origins.length ? origins.map((origin) => JSON.stringify(origin)).join(", ") : '"https://<宿主前端地址，需与凭据 allowedOrigins 一致>"';
}

/** ⑧宿主后端出票代理模板（约 50 行；凭据走环境变量，绝不写入明文）。 */
export function buildTicketProxyTemplate(ctx: EmbedContext): string {
  const base = ctx.platformBase || "https://<平台网关地址>";
  const backend = ctx.hostBackendBase || "https://<宿主后端地址>";
  return `/**
 * 宿主后端出票代理（Node.js + Express 示例，约 50 行，占位符已按本应用填好）。
 * 应用编码：${ctx.appCode}
 * 红线：集成凭据只保存在宿主后端（环境变量/密钥管理），不得下发到浏览器。
 */
const express = require("express");
const app = express();
app.use(express.json());

// ← 第⑧步签发的集成凭据（格式 credentialId:secret），务必放环境变量：
const API_KEY = process.env.AGENT_PLATFORM_API_KEY || "${ctx.credentialId || "<credentialId>"}:<secret>";
// 平台出票端点：
const PLATFORM = "${base}";
// 宿主前端来源白名单（必须与凭据 allowedOrigins 一致）：
const ALLOWED_ORIGINS = [${originList(ctx.allowedOrigins)}];

app.post("/embed/ticket", async (req, res) => {
  const origin = req.get("Origin") || "";
  if (!ALLOWED_ORIGINS.includes(origin)) {
    return res.status(403).json({ error: "origin_not_allowed" });
  }
  // TODO：校验宿主自身登录态，把已登录用户透传为平台 userId：
  const userId = req.user?.id;
  if (!userId) {
    return res.status(401).json({ error: "host_login_required" });
  }
  try {
    const response = await fetch(\`$\{PLATFORM\}/embed/ticket\`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: \`ApiKey $\{API_KEY\}\`,
        Origin: origin,
      },
      body: JSON.stringify({ appCode: "${ctx.appCode}", userId }),
    });
    const body = await response.json();
    if (!response.ok) {
      return res.status(response.status).json(body);
    }
    // 每个请求都要重新出票，禁止缓存或复用短票。
    res.set("Cache-Control", "no-store").json({ ticket: body.ticket ?? body.data?.ticket });
  } catch (error) {
    res.status(502).json({ error: "platform_unavailable" });
  }
});

app.listen(8080, () => console.log("ticket proxy on :8080"));
// 宿主前端调用：POST ${backend}/embed/ticket（携带宿主会话 Cookie）；
// 提示：凭据 allowedOrigins 必须包含宿主前端地址（精确 origin），否则出票 403。`;
}

/** ⑧宿主前端嵌入 HTML（assistant.js script + init，占位符已按本应用填好）。 */
export function buildHostEmbedHtml(ctx: EmbedContext): string {
  const base = ctx.platformBase || "https://<平台网关地址>";
  const backend = ctx.hostBackendBase || "https://<宿主后端地址>";
  const originNote = ctx.allowedOrigins.length
    ? `<!-- 宿主前端地址：${ctx.allowedOrigins.join("、")}（必须与凭据 allowedOrigins 一致，精确 origin 含协议与端口）。 -->`
    : "<!-- 提示：allowedOrigins 需包含宿主前端地址（精确 origin，含协议与端口）。 -->";
  return `<!-- 宿主前端嵌入片段（应用 ${ctx.appCode}）：复制即用 -->
${originNote}
<div id="agent-platform-assistant"></div>
<script src="${base}/static/assistant.js"><\/script>
<script>
  window.AIAssistant.init({
    endpoint: "${base}",
    appCode: "${ctx.appCode}",${ctx.credentialId ? `\n    integrationId: "${ctx.credentialId}",` : ""}
    // 每次调用向宿主后端申请一次性短票，集成凭据仅保存在后端。
    ticket: function () {
      return fetch("${backend}/embed/ticket", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        credentials: "include",
      }).then(function (r) { return r.json(); }).then(function (b) { return b.ticket; });
    },
    onHostEvent: function (event) {
      // 七个标准事件：ready/opened/closed/run-started/approval-required/result/error
      if (event.event === "result") console.log("assistant result", event.runId, event.status);
    },
  });
<\/script>`;
}

/**
 * 草稿续接（卡面"状态与续接"）：按 documentSha256 在平台技能列表里关联回显已建草稿。
 * 关联字段：skill.versions[].definition.importSource.documentSha256（导入时服务端落库）。
 * preview 未返回指纹（演示环境）时回退按向导记录的 createdDrafts 编码匹配。
 */
export function matchCreatedDrafts(
  skills: any[],
  documentSha256: string,
  knownCodes: string[],
): CreatedDraft[] {
  const found: CreatedDraft[] = [];
  if (documentSha256) {
    for (const skill of skills) {
      const source = skill?.definition?.importSource ?? skill?.versions?.[0]?.definition?.importSource;
      if (source?.kind === "OPENAPI" && source.documentSha256 === documentSha256) {
        found.push(toCreatedDraft(skill));
      }
    }
  }
  if (!found.length) {
    for (const code of knownCodes) {
      const skill = skills.find((item) => item?.code === code);
      if (skill) found.push(toCreatedDraft(skill));
    }
  }
  return found;
}

function toCreatedDraft(skill: any): CreatedDraft {
  const versions = Array.isArray(skill?.versions) ? skill.versions : [];
  const version = Number(versions[0]?.versionNo ?? versions[0]?.version ?? 1);
  return {
    code: String(skill.code),
    name: String(skill.name ?? skill.code),
    version: Number.isInteger(version) && version > 0 ? version : 1,
    status: String(skill.status ?? versions[0]?.status ?? "DRAFT"),
  };
}

/** ⑤验收结果归一：真实回包 {ok/passed, results[]}；演示回包 {status}。失败一律可见。 */
export function acceptancePassed(response: any): boolean {
  if (typeof response?.ok === "boolean") return response.ok;
  if (typeof response?.passed === "boolean") return response.passed;
  return response?.status === "ACCEPTED" || response?.status === "PUBLISHED";
}

/** 连接测试结果归一（同口径：演示回包 {status:'ACCEPTED'} 视为通过）。 */
export function connectionPassed(response: any): boolean {
  return acceptancePassed(response);
}

/** ⑤验收用例载荷（与既有 acceptance API 逐字段一致；expectArgs 缺省省略）。 */
export function acceptanceCases(question: string, skillCode: string): Array<Record<string, unknown>> {
  return [{ question, expectSelected: skillCode }];
}

/** 应用编码预填：kebab-case（编码规范 §1：业务域-用途，禁用 ap- 前缀）。 */
export function deriveAppCode(forms: OperationForm[]): string {
  const stem = forms[0]?.code || "assistant";
  const base = stem.replace(/_+/g, "-").replace(/[^a-z0-9-]/g, "");
  return `${base}-assistant`.slice(0, 64);
}

/** 需要管理员的步骤提示（卡面角色矩阵：非 ADMIN 显式提示，允许保存草稿转交）。 */
export const ADMIN_HANDOVER_NOTE = "此步需管理员：可先完成前面步骤并保留向导草稿（关闭后自动保存），转交管理员从同一位置恢复继续。";
