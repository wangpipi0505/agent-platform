<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { useApi, useAuth } from "../../../../shared/api";
import { dictValue } from "../../../../shared/dict";
import ErrorMessage from "../../../../shared/components/ErrorMessage.vue";
import EmptyState from "../../../../shared/components/EmptyState.vue";
import Wizard, { type WizardStepDef } from "../../../../shared/components/Wizard.vue";
import SchemaForm from "../../../../shared/components/SchemaForm.vue";
import { confirmDanger } from "../../../../shared/components/DangerConfirm";
import { buildOpenApiImport, documentProblem, importAuthLabel, type OpenApiOperation } from "../../../../shared/openapi-import";
import {
  ADMIN_HANDOVER_NOTE,
  WIZARD_STEPS,
  acceptanceCases,
  acceptancePassed,
  buildEvalCases,
  buildEvalSkeleton,
  buildHostEmbedHtml,
  buildPromptDescription,
  buildTicketProxyTemplate,
  connectionPassed,
  deriveAppCode,
  emptyQuickBuildValue,
  matchCreatedDrafts,
  prefillOperationForm,
  type CreatedDraft,
  type QuickBuildValue,
  type SkeletonCase,
} from "../../../../shared/quick-build";
import { buildEnvironmentConfirmation, isGateRejection, type EnvironmentConfirmation, type GateRejection, type PublishPrecheck } from "../../publish-gate";
import { observeEvaluation } from "../../evaluation-observer";

/**
 * U04 一站式快速构建向导：从接口文档到嵌入代码，一个向导走完。
 *
 * 八步（卡面 §2）：①提供 OpenAPI（el-upload/粘贴 ≤1MiB→preview）→ ②勾选操作
 * （supported 徽标+diagnostics；readonly 预填：GET→readonly，非 GET→sideEffect+审批链提示）
 * → ③批量补契约（每操作一张 SchemaForm 卡，code/name/职责预填可改，errorSemantics 默认
 * 一条通用业务错误映射）→ ④创建技能草稿（import-openapi create 批量；失败逐操作列原因
 * 可返回③修）→ ⑤技能验收自动跑（模型自检前移；逐技能 connection-test→acceptance；
 * 进度条+逐项结果；失败跳过/重试/中止三选）→ ⑥应用配置（应用名/编码+模型条目+系统提示词
 * 自动生成并绑定：复用「按说明生成初稿」链路→可编辑预览→确认后保存，P3 生成物是草稿；
 * 技能绑定=全部新技能精确版本可去勾）→ ⑦评测与发布（评测骨架自动生成+合成兜底→数据集→
 * 候选评测自动跑→预检→确认发布 DangerConfirm 展示对象与 digest）→ ⑧嵌入片段（三段一键
 * 复制：凭据签发结果/出票代理模板/嵌入 HTML；secret 只展示一次）。
 *
 * 状态与续接：中途关闭草稿自动保存（Wizard/drafts.ts）；恢复后按 documentSha256 关联
 * 平台已建技能草稿回显，从④起续接。
 * 凭证红线：⑧签发响应（明文）只进运行时内存，绝不写入向导草稿值（草稿会持久化）。
 * API 纪律：纯前端编排既有 API，零后端改动。
 */
const emit = defineEmits<{ close: []; finished: [appCode: string] }>();
const api = useApi();
const auth = useAuth();
const isAdmin = computed(() => auth.roles.includes("ADMIN"));

const step = ref(0);
const value = ref<QuickBuildValue>(emptyQuickBuildValue());
const wizardRef = ref<InstanceType<typeof Wizard> | null>(null);
const steps: WizardStepDef[] = WIZARD_STEPS;

// —— 运行时状态（绝不进草稿值：预览结果、验收/评测/发布回执与凭据明文） ——
const busy = ref(false);
const error = ref("");
const preview = ref<{ operations: OpenApiOperation[]; warnings: unknown[]; documentSha256?: string } | undefined>();
const lastPreviewDocument = ref("");
const relatedDrafts = ref<CreatedDraft[]>([]);
const uploadFileName = ref("");
const generating = ref(false);
const generationError = ref("");
const templateBusy = ref(false);
const modelEntries = ref<any[]>([]);
const modelEntriesLoading = ref(false);
const selfTest = ref<{ ok: boolean; text: string } | null>(null);
const selfTestBusy = ref(false);
const acceptBusy = ref(false);
const acceptProgress = ref({ done: 0, total: 0 });
const acceptResults = ref<Record<string, { connection: string; acceptance: string; passed: boolean; skipped: boolean; reason: string }>>({});
const acceptAborted = ref(false);
const acceptQuestions = ref<Record<string, string>>({});
const skeletonReady = ref(false);
const evalBusy = ref(false);
const evalReport = ref<any>();
const evalNotice = ref("");
const precheck = ref<PublishPrecheck | null>(null);
const precheckStale = ref(false);
const gateBlocked = ref<GateRejection | null>(null);
const published = ref<any>(null);
const environmentConfirmation = ref<EnvironmentConfirmation | null>(null);
const issuedCredential = ref<any>(null);
const issueBusy = ref(false);
const appSaved = ref(false);
const appDraftRev = ref(1);
const templateVersion = ref(1);
const draftCreateReasons = ref<{ op: string; message: string }[]>([]);
const draftWarnings = ref<string[]>([]);

const operations = computed(() => preview.value?.operations || []);
const selectedSupported = computed(() =>
  operations.value.filter((op) => op.supported && value.value.selectedOps.includes(op.operationId)),
);
const passedSkills = computed(() =>
  value.value.createdDrafts.filter((draft) => acceptResults.value[draft.code]?.passed),
);
/** 参与后续步骤的技能：本会话以验收结果为准；恢复会话（运行时结果已清）以草稿记录的绑定为回显口径。 */
const effectiveSkills = computed(() => {
  if (acceptanceCleared.value) return passedSkills.value;
  const bound = new Set(value.value.boundSkills.map((item) => item.code));
  return value.value.createdDrafts.filter((draft) => bound.has(draft.code));
});
/** ⑥绑定勾选（可去勾）：与 boundSkills {code, version} 双向同步。 */
const boundCodes = computed({
  get: () => value.value.boundSkills.map((item) => item.code),
  set: (codes: string[]) => {
    value.value.boundSkills = codes
      .map((code) => {
        const known = value.value.boundSkills.find((item) => item.code === code)
          ?? value.value.createdDrafts.find((draft) => draft.code === code);
        return known ? { code, version: known.version } : null;
      })
      .filter((item): item is { code: string; version: number } => !!item);
  },
});
const promptDescription = computed(() =>
  buildPromptDescription(value.value.createdDrafts, value.value.forms, value.value.businessNotes),
);
const embedContext = computed(() => ({
  appCode: value.value.app.code,
  credentialId: issuedCredential.value?.id ? String(issuedCredential.value.id) : undefined,
  allowedOrigins: listOrigins(value.value.allowedOriginsText),
}));

function listOrigins(text: string): string[] {
  return [...new Set(text.split(/[\s,，\n]+/).map((item) => item.trim()).filter(Boolean))];
}

function failure(e: any, fallback = "操作失败，请稍后重试") {
  const message = !e?.message || e.message === "Network Error" ? "网络请求失败，请检查网关连接后重试" : e.message;
  error.value = `${message}${e?.traceId ? `（追踪号：${e.traceId}）` : ""}` || fallback;
}

// —— ① 提供 OpenAPI：el-upload（替换原生 file input）+ 粘贴，1MiB 上限同现有 ——

async function onFileChange(upload: any) {
  const raw = upload?.raw ?? upload?.file ?? null;
  uploadFileName.value = "";
  if (!raw) return;
  if (raw.size > 1048576) {
    error.value = "文件超过 1 MiB，请缩小后重试";
    return;
  }
  try {
    value.value.document = await raw.text();
    uploadFileName.value = String(raw.name ?? "");
    error.value = "";
    // 上传读取完成即自动解析（与粘贴自动解析同口径）。
    await inspect();
  } catch {
    error.value = "无法读取文件，请重新选择或粘贴文本";
  }
}

async function inspect() {
  const problem = documentProblem(value.value.document);
  if (problem) {
    error.value = problem;
    return;
  }
  const source = value.value.document;
  busy.value = true;
  error.value = "";
  try {
    const response = await api<any>("/admin/skills/import-openapi/preview", "POST", { document: source });
    if (value.value.document !== source) return;
    preview.value = response;
    lastPreviewDocument.value = source;
    value.value.documentSha256 = String(response?.documentSha256 ?? "");
    // 默认全选支持导入的操作：减少基准步数（U04-01 口径）。
    value.value.selectedOps = (response?.operations ?? [])
      .filter((op: OpenApiOperation) => op.supported)
      .map((op: OpenApiOperation) => op.operationId);
  } catch (e) {
    failure(e);
  } finally {
    busy.value = false;
  }
}

// 文档内容变化才失效预览（恢复草稿回填同一文档时不清已恢复的勾选）。
watch(
  () => value.value.document,
  (document) => {
    if (document === lastPreviewDocument.value) return;
    preview.value = undefined;
    value.value.selectedOps = [];
    error.value = "";
  },
);

// 粘贴后自动解析（1 秒去抖）：粘贴是文本填充不算交互动作，自动解析减少基准步数（U04-01）。
let pasteTimer: ReturnType<typeof setTimeout> | undefined;
function onDocumentPaste() {
  clearTimeout(pasteTimer);
  pasteTimer = setTimeout(() => {
    if (!value.value.document.trim() || busy.value) return;
    if (value.value.document === lastPreviewDocument.value) return;
    void inspect();
  }, 1000);
}

// —— ② 勾选操作：进入③时完成 readonly 预填（prefillOperationForm） ——

function toContracts() {
  if (!selectedSupported.value.length) {
    error.value = "请至少选择一个支持导入的操作";
    return;
  }
  value.value.forms = selectedSupported.value.map((op) => prefillOperationForm(op).form);
  if (!value.value.app.code) value.value.app.code = deriveAppCode(value.value.forms);
  if (!value.value.app.name) value.value.app.name = `${value.value.forms[0]?.name || "业务"}助手`;
  error.value = "";
  step.value = 2;
}

const diagnostic = (item: unknown) => (typeof item === "string" ? item : JSON.stringify(item));

/** 卡面角色矩阵：requiresAuth 操作对非 ADMIN 显式提示，可保存草稿转交。 */
function needsAdmin(op: OpenApiOperation): boolean {
  return !!op.requiresAuth && !isAdmin.value;
}

// —— ③ 契约卡 Schema（SchemaForm 数据模式；字段与既有导入第二步一致，仅呈现表单化） ——

const CONTRACT_FORM_SCHEMA: Record<string, unknown> = {
  type: "object",
  properties: {
    code: { type: "string", title: "技能编码", description: "小写字母开头，小写字母/数字/下划线，2–64 位" },
    name: { type: "string", title: "技能名称" },
    capability: { type: "string", title: "能力职责" },
    applicable: { type: "string", title: "适用范围" },
    excluded: { type: "string", title: "不适用范围" },
    example: { type: "string", title: "参数示例" },
    execution: {
      type: "object",
      title: "执行属性",
      properties: {
        readonly: { type: "boolean", title: "只读操作" },
        sideEffect: { type: "boolean", title: "存在副作用" },
        idempotent: { type: "boolean", title: "支持幂等" },
        cancellable: { type: "boolean", title: "支持取消" },
      },
    },
    roles: { type: "string", title: "所需角色（逗号分隔；默认空=按平台缺省）" },
    confirmRoles: { type: "string", title: "写操作确认角色（逗号分隔）" },
    attributes: {
      type: "array",
      title: "守卫属性（查询技能需声明，范围来自已验证身份）",
      items: {
        type: "object",
        properties: {
          name: { type: "string", title: "参数名" },
          values: { type: "string", title: "静态收窄范围（逗号分隔，可留空）" },
        },
      },
    },
    authRef: { type: "string", title: "已登记的认证引用（secret_ref，仅管理员）" },
    timeoutMs: { type: "integer", title: "超时（毫秒）", minimum: 100, maximum: 600000 },
    summaryTemplate: { type: "string", title: "返回摘要模板" },
    structuredPath: { type: "string", title: "结构化结果路径" },
    errors: {
      type: "array",
      title: "失败语义（默认合成一条通用业务错误映射，可改）",
      items: {
        type: "object",
        properties: {
          code: { type: "string", title: "业务错误码" },
          message: { type: "string", title: "含义与处理说明" },
          retryable: { type: "boolean", title: "允许重试" },
        },
      },
    },
  },
};

function opByForm(operationId: string): OpenApiOperation {
  return operations.value.find((op) => op.operationId === operationId)!;
}

/** 保存门本地预检：逐操作跑同一套 buildOpenApiImport 校验，失败原因逐操作列出。 */
function validateContracts(): { op: string; message: string }[] {
  const reasons: { op: string; message: string }[] = [];
  for (const form of value.value.forms) {
    try {
      buildOpenApiImport(value.value.document, value.value.baseUrl, operations.value, [form], isAdmin.value);
    } catch (e: any) {
      reasons.push({ op: form.operationId, message: String(e?.message ?? e) });
    }
  }
  if (!value.value.baseUrl.trim() && !reasons.some((reason) => /服务地址/.test(reason.message)))
    reasons.unshift({ op: "全局", message: "请填写服务基础地址（baseUrl）" });
  return reasons;
}

// —— ④ 创建技能草稿（import-openapi create 批量） ——

async function createDrafts() {
  draftCreateReasons.value = [];
  draftWarnings.value = [];
  const local = validateContracts();
  if (local.length) {
    draftCreateReasons.value = local;
    error.value = "存在未通过保存门预检的契约，请按下方逐操作原因返回上一步修正";
    return;
  }
  busy.value = true;
  error.value = "";
  try {
    const body = buildOpenApiImport(value.value.document, value.value.baseUrl, operations.value, value.value.forms, isAdmin.value);
    const response = await api<any>("/admin/skills/import-openapi", "POST", body);
    const drafts: CreatedDraft[] = (response?.drafts ?? []).map((draft: any) => normalizeDraft(draft));
    value.value.createdDrafts = mergeDrafts(value.value.createdDrafts, drafts);
    draftWarnings.value = (response?.warnings ?? []).map(diagnostic);
    value.value.boundSkills = drafts.map((draft) => ({ code: draft.code, version: draft.version }));
    ElMessage.success(`已创建 ${drafts.length} 个技能草稿`);
    await refreshRelatedDrafts();
  } catch (e: any) {
    // 批量失败：本地逐操作预检归因 + 服务端消息归到对应操作（如编码冲突）。
    const reasons = validateContracts();
    const message = String(e?.message ?? e);
    const hit = value.value.forms.find((form) => message.includes(form.operationId) || message.includes(form.code));
    reasons.push({ op: hit ? hit.operationId : "批量", message });
    draftCreateReasons.value = reasons;
    error.value = "创建草稿失败：请按下方逐操作原因返回上一步修正";
  } finally {
    busy.value = false;
  }
}

function normalizeDraft(draft: any): CreatedDraft {
  const version = Number(draft?.versions?.[0]?.versionNo ?? draft?.version ?? draft?.currentVersion ?? 1);
  return {
    code: String(draft?.code ?? ""),
    name: String(draft?.name ?? draft?.code ?? ""),
    version: Number.isInteger(version) && version > 0 ? version : 1,
    status: String(draft?.status ?? "DRAFT"),
  };
}

function mergeDrafts(current: CreatedDraft[], incoming: CreatedDraft[]): CreatedDraft[] {
  const map = new Map(current.map((draft) => [draft.code, draft]));
  for (const draft of incoming) map.set(draft.code, draft);
  return [...map.values()];
}

/** 草稿续接：按 documentSha256 关联平台已建草稿（恢复向导或创建后回显状态）。 */
async function refreshRelatedDrafts() {
  if (!value.value.documentSha256 && !value.value.createdDrafts.length) return;
  try {
    const skills = await api<any[]>("/admin/skills");
    const matched = matchCreatedDrafts(skills, value.value.documentSha256, value.value.createdDrafts.map((draft) => draft.code));
    if (matched.length) {
      relatedDrafts.value = matched;
      if (!value.value.createdDrafts.length) {
        // 恢复场景：④之前草稿记录丢失时，以平台事实回显并从④续接。
        value.value.createdDrafts = matched;
        value.value.boundSkills = matched.map((draft) => ({ code: draft.code, version: draft.version }));
      }
    }
  } catch {
    // 目录读取失败不阻塞向导（续接信息仅回显用）。
  }
}

// —— ⑤ 技能验收自动跑：模型自检前移；connection-test → acceptance；进度+逐项结果 ——

async function loadModelEntries() {
  if (modelEntriesLoading.value) return;
  modelEntriesLoading.value = true;
  try {
    const rows = await api<any[]>("/admin/model-entries");
    modelEntries.value = Array.isArray(rows) ? rows : [];
  } catch {
    modelEntries.value = [];
  } finally {
    modelEntriesLoading.value = false;
  }
}

const selectedEntry = computed(() =>
  modelEntries.value.find((entry) => String(entry.id) === value.value.modelEntryId),
);

async function runSelfTest() {
  selfTest.value = null;
  if (!selectedEntry.value) return;
  const id = selectedEntry.value.id;
  selfTestBusy.value = true;
  try {
    const result = await api<any>(`/admin/model-entries/${encodeURIComponent(String(id))}/test`, "POST");
    const checks = Array.isArray(result?.checks) ? result.checks : [];
    const passed = checks.filter((check: any) => check.status === "PASS").length;
    if (result?.ok === false) {
      selfTest.value = { ok: false, text: [result?.stage, result?.reason].filter(Boolean).join("：") || "模型条目自检未通过" };
      return;
    }
    selfTest.value = {
      ok: true,
      text: `自检通过：${result?.model || selectedEntry.value.displayName || selectedEntry.value.modelName || "模型"}${result?.latencyMs ? `，${result.latencyMs}ms` : ""}${checks.length ? `，${passed}/${checks.length} 项检查通过` : ""}`,
    };
  } catch (e: any) {
    selfTest.value = { ok: false, text: e?.message || "模型条目自检失败，请先到模型管理完成自检" };
  } finally {
    selfTestBusy.value = false;
  }
}

async function runConnectionTest(draft: CreatedDraft): Promise<string> {
  try {
    const response = await api<any>(
      `/admin/skills/${encodeURIComponent(draft.code)}/drafts/${draft.version}/connection-test`,
      "POST",
      { inputs: {}, requestId: crypto.randomUUID() },
    );
    return connectionPassed(response) ? "" : `连接测试未通过：${response?.status ?? "未通过"}`;
  } catch (e: any) {
    return e?.message || "连接测试失败";
  }
}

async function runAcceptance(draft: CreatedDraft, question: string): Promise<string> {
  if (!selectedEntry.value) return "请先选择模型条目";
  try {
    const response = await api<any>(
      `/admin/skills/${encodeURIComponent(draft.code)}/drafts/${draft.version}/acceptance`,
      "POST",
      { modelEntryId: selectedEntry.value.id, cases: acceptanceCases(question, draft.code) },
    );
    if (!acceptancePassed(response)) return `选型验收未通过：${response?.status ?? "未通过"}`;
    // 验收通过即发布该草稿版本（服务端按验收证据复核）：⑥绑定需要精确已发布版本。
    try {
      await api(`/admin/skills/${encodeURIComponent(draft.code)}/drafts/${draft.version}/publish`, "POST");
      return "";
    } catch (e: any) {
      return `验收通过但发布被拒：${e?.message || "请到技能详情完成发布"}`;
    }
  } catch (e: any) {
    return e?.message || "选型验收失败";
  }
}

/** 验收问法：技能名+职责（帮助模型正确选中技能；可改）。 */
function questionFor(draft: CreatedDraft): string {
  const form = value.value.forms.find((item) => item.code === draft.code);
  return `请${form?.name || draft.name}：${form?.capability || "执行该技能"}`;
}

async function runAcceptanceAll() {
  if (acceptBusy.value || !selectedEntry.value) {
    if (!selectedEntry.value) error.value = "请先选择模型条目";
    return;
  }
  error.value = "";
  acceptAborted.value = false;
  acceptResults.value = {};
  acceptBusy.value = true;
  const targets = value.value.createdDrafts.slice();
  acceptProgress.value = { done: 0, total: targets.length };
  for (const draft of targets) {
    if (acceptAborted.value) break;
    const question = acceptQuestions.value[draft.code] || questionFor(draft);
    acceptQuestions.value[draft.code] = question;
    const connection = await runConnectionTest(draft);
    const acceptance = connection ? "" : await runAcceptance(draft, question);
    acceptResults.value = {
      ...acceptResults.value,
      [draft.code]: {
        connection,
        acceptance,
        passed: !connection && !acceptance,
        skipped: false,
        reason: connection || acceptance,
      },
    };
    acceptProgress.value = { ...acceptProgress.value, done: acceptProgress.value.done + 1 };
  }
  acceptBusy.value = false;
}

async function retrySkill(draft: CreatedDraft) {
  if (acceptBusy.value) return;
  acceptBusy.value = true;
  const question = acceptQuestions.value[draft.code] || questionFor(draft);
  const connection = await runConnectionTest(draft);
  const acceptance = connection ? "" : await runAcceptance(draft, question);
  acceptResults.value = {
    ...acceptResults.value,
    [draft.code]: { connection, acceptance, passed: !connection && !acceptance, skipped: false, reason: connection || acceptance },
  };
  acceptBusy.value = false;
}

function skipSkill(draft: CreatedDraft) {
  acceptResults.value = {
    ...acceptResults.value,
    [draft.code]: { ...(acceptResults.value[draft.code] ?? { connection: "", acceptance: "", reason: "" }), passed: false, skipped: true, reason: "已手动跳过：该技能保留草稿，不参与本次构建" },
  };
}

function abortAcceptance() {
  acceptAborted.value = true;
}

const acceptanceCleared = computed(() => {
  const drafts = value.value.createdDrafts;
  if (!drafts.length) return false;
  return drafts.every((draft) => {
    const result = acceptResults.value[draft.code];
    return !!result && (result.passed || result.skipped);
  });
});

// —— ⑥ 应用配置：应用创建 + 模型/技能绑定 + 系统提示词自动生成并绑定 ——

/** 复用 CreatePromptTemplateDialog「按说明生成初稿」同款生成链路（POST 生成→可编辑预览）。
 *  点击按钮即显式确认"说明可对外发送"（P3：生成物是草稿，确认后仍需在保存前人工复核）。 */
async function generatePrompt() {
  if (generating.value || !promptDescription.value.trim()) return;
  generating.value = true;
  generationError.value = "";
  try {
    const draft = await api<{ name: string; content: string }>(
      "/admin/prompt-template-drafts/generate",
      "POST",
      { description: promptDescription.value, dataClassification: "public" },
    );
    if (typeof draft?.content !== "string" || !draft.content.trim()) throw new Error("模型未返回可用初稿");
    // P3：生成物是草稿——先入可编辑预览，人工确认后才保存。
    value.value.promptContent = draft.content;
    value.value.promptName = draft.name || `${value.value.app.name}系统提示词`;
    if (!value.value.promptTemplateCode) value.value.promptTemplateCode = `${value.value.app.code || "quick_build"}_prompt`.slice(0, 64);
    value.value.promptProvenance = `生成来源：技能职责清单（${value.value.createdDrafts.map((item) => item.code).join("、") || "无"}）+ 业务说明（${value.value.businessNotes.trim() ? `${value.value.businessNotes.trim().length} 字` : "未填写"}）`;
  } catch (e: any) {
    generationError.value = e?.message || "生成初稿失败，请稍后重试；也可以直接在下方手动撰写系统提示词";
  } finally {
    generating.value = false;
  }
}

function confirmPrompt() {
  if (!value.value.promptContent.trim()) {
    generationError.value = "请先生成或在下方直接填写系统提示词";
    return;
  }
  generationError.value = "";
  ElMessage.success(value.value.promptScope === "INLINE" ? "已采用该提示词（保存应用时作为内联系统提示词）" : "已采用该提示词（保存应用时发布为模板并绑定）");
}

async function saveApp() {
  error.value = "";
  const code = value.value.app.code.trim();
  const name = value.value.app.name.trim();
  if (!name) return void (error.value = "请填写智能体名称");
  if (!/^[a-z][a-z0-9-]{1,63}$/.test(code)) return void (error.value = "应用编码需以小写字母开头，使用小写字母/数字/连字符，2–64 位");
  if (!selectedEntry.value) return void (error.value = "请选择推理模型条目");
  const bound = value.value.boundSkills.filter((item) => effectiveSkills.value.some((draft) => draft.code === item.code));
  if (!bound.length) return void (error.value = "请至少绑定一个已验收通过的技能");
  busy.value = true;
  try {
    if (value.value.promptScope === "TEMPLATE") await ensureTemplatePublished();
    if (!appSaved.value) {
      const created = await api<any>("/admin/apps", "POST", { code, name, type: "CHAT", description: value.value.app.description?.trim() || "" });
      appDraftRev.value = Number(created?.draftRev ?? 1);
      appSaved.value = true;
    } else {
      const updated = await api<any>(`/admin/apps/${encodeURIComponent(code)}`, "PUT", { draftRev: appDraftRev.value, name, description: value.value.app.description?.trim() || "" });
      appDraftRev.value = Number(updated?.draftRev ?? appDraftRev.value);
    }
    const config: Record<string, unknown> = {
      modelBinding: { modelEntryId: selectedEntry.value.id },
      skillRefs: bound.map((item) => ({ code: item.code, version: item.version })),
    };
    if (value.value.promptScope === "INLINE") {
      config.systemPrompt = value.value.promptContent;
    } else {
      config.promptSource = "TEMPLATE";
      config.promptRefs = [{ code: value.value.promptTemplateCode.trim(), version: templateVersion.value }];
    }
    const saved = await api<any>(`/admin/apps/${encodeURIComponent(code)}/config`, "PUT", { draftRev: appDraftRev.value, config });
    appDraftRev.value = Number(saved?.draftRev ?? appDraftRev.value + 1);
    precheckStale.value = true;
    ElMessage.success("应用与配置已保存（提示词已绑定）；已自动生成评测骨架并开始评测");
    await refreshRelatedDrafts();
    // ⑥→⑦ 自动推进：保存即生成评测骨架并自动评测+预检（卡面"候选评测自动跑"）。
    buildSkeleton();
    step.value = 6;
    void runEvaluationAndPrecheck();
  } catch (e: any) {
    if (e?.status === 409) error.value = "编码冲突或草稿修订已变化：" + (e?.message || "请修改编码或重试");
    else failure(e, "保存应用失败");
  } finally {
    busy.value = false;
  }
}

/** 模板落位（二选一之 TEMPLATE）：先建草稿再发布 v1；编码冲突给出可读提示。 */
async function ensureTemplatePublished() {
  if (templateBusy.value) return;
  const code = value.value.promptTemplateCode.trim();
  if (!/^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(code)) throw new Error("模板编码应以英文字母开头，最多 64 位字母/数字/下划线/连字符");
  if (!value.value.promptContent.trim()) throw new Error("请先填写提示词内容");
  templateBusy.value = true;
  try {
    await api("/admin/prompt-templates", "POST", {
      code,
      name: value.value.promptName || `${value.value.app.name}系统提示词`,
      content: value.value.promptContent,
      variables: [],
    });
    const publishedVersion = await api<any>(`/admin/prompt-templates/${encodeURIComponent(code)}/versions/1/publish`, "POST");
    templateVersion.value = Number(publishedVersion?.version ?? 1);
  } catch (e: any) {
    if (e?.status === 409) throw new Error("模板编码已存在，请更换模板编码");
    throw e;
  } finally {
    templateBusy.value = false;
  }
}

// —— ⑦ 评测与发布：骨架自动生成（合成兜底）→ 数据集 → 候选评测自动跑 → 预检 → 确认发布 ——

function buildSkeleton() {
  const drafts = value.value.boundSkills
    .filter((item) => effectiveSkills.value.some((skill) => skill.code === item.code))
    .map((item) => value.value.createdDrafts.find((draft) => draft.code === item.code))
    .filter((draft): draft is CreatedDraft => !!draft);
  value.value.skeleton = buildEvalSkeleton(drafts, value.value.forms, operations.value);
  if (!value.value.datasetVersion) {
    const day = new Date().toISOString().slice(0, 10).replace(/-/g, "");
    value.value.datasetVersion = `wizard-${value.value.app.code || "build"}-${day}`.slice(0, 64);
  }
  skeletonReady.value = true;
}

/**
 * 候选身份获取（双环境兼容）：先跑预检——fixture/门禁放行环境直接 200 返回
 * draftRev+candidateSha256；真实 BLOCKING 门禁在缺少报告时 409（body 无候选身份），
 * 此时回落应用详情的 draftRev+candidateSha256。评测 ACCEPTED 后再预检绑定报告，
 * 最后确认发布——与发布面板 check→evaluate→bind→commit 同链路，不新造 API。
 */
async function resolveCandidate(): Promise<{ draftRev: number; candidateSha256: string }> {
  const path = `/admin/apps/${encodeURIComponent(value.value.app.code)}/publish/precheck`;
  try {
    const first = await api<PublishPrecheck>(path, "POST");
    if (first?.candidateSha256) return { draftRev: Number(first.draftRev), candidateSha256: String(first.candidateSha256) };
  } catch (e: any) {
    if (!isGateRejection(e)) throw e;
    // 409 门禁拦截（BLOCKING 且暂无报告）：候选身份改从应用详情取。
  }
  const detail = await api<any>(`/admin/apps/${encodeURIComponent(value.value.app.code)}`);
  const candidateSha256 = String(detail?.candidateSha256 ?? "");
  if (!candidateSha256) throw new Error("无法确定候选摘要（candidateSha256）：请重新保存配置后重试");
  return { draftRev: Number(detail?.draftRev ?? appDraftRev.value), candidateSha256 };
}

async function runEvaluationAndPrecheck() {
  if (evalBusy.value) return;
  if (!value.value.boundSkills.length) {
    error.value = "请先保存应用配置并绑定技能";
    return;
  }
  const cases = buildEvalCases(value.value.skeleton);
  if (!cases.length) {
    error.value = "评测骨架全部用例均需人工补用例：请补齐入参/输出契约后重试，或返回上一步调整技能";
    return;
  }
  if (!value.value.datasetVersion.trim()) {
    error.value = "请填写数据集版本";
    return;
  }
  error.value = "";
  gateBlocked.value = null;
  environmentConfirmation.value = null;
  evalBusy.value = true;
  try {
    // 1) 候选身份（预检 200 或回落应用详情）。
    const candidate = await resolveCandidate();
    // 2) 建数据集并自动跑候选评测（评测服务冻结数据集与候选）。
    const report = await api<any>("/admin/evaluations", "POST", {
      appCode: value.value.app.code,
      draftRev: candidate.draftRev,
      candidateSha256: candidate.candidateSha256,
      datasetVersion: value.value.datasetVersion.trim(),
      cases,
    });
    evalReport.value = report;
    evalNotice.value = "";
    // 3) 观察到终态（复用评测观察器；fixture 回包已是终态时立即返回）。
    const observer = new AbortController();
    await observeEvaluation(report, {
      api: (path, method, body, signal) => api(path, method ?? "GET", body, signal),
      signal: observer.signal,
      canResume: () => !!auth.user?.principalId && auth.user.principalId === report.createdBy && auth.can("edit"),
      publish: (next: any) => {
        evalReport.value = next;
      },
      notice: (notice: any) => {
        evalNotice.value = notice?.message ?? "";
      },
    });
    observer.abort();
    if (evalReport.value?.status !== "ACCEPTED") {
      evalNotice.value = evalNotice.value || "评测未通过：请查看下方断言差异，可返回上一步修改提示词后重跑";
      return;
    }
    // 4) 预检绑定报告（此刻评测门禁应有 ACCEPTED 证据）。
    const boundPrecheck = await api<PublishPrecheck>(`/admin/apps/${encodeURIComponent(value.value.app.code)}/publish/precheck`, "POST");
    precheck.value = boundPrecheck;
    precheckStale.value = false;
    if (boundPrecheck.environmentConfirmationRequired === true) confirmEnvironmentFor(boundPrecheck);
  } catch (e: any) {
    if (isGateRejection(e)) {
      gateBlocked.value = { status: e.status, code: e.code, message: e.message, traceId: e.traceId };
      evalNotice.value = "发布被评测门禁拦截：请查看评测报告的断言差异，可返回上一步修改提示词后重跑评测";
      return;
    }
    failure(e, "评测或预检失败");
  } finally {
    evalBusy.value = false;
  }
}

/** 演示/非生产发布确认（与服务端 buildEnvironmentConfirmation 同口径）。 */
function confirmEnvironmentFor(target: PublishPrecheck) {
  const selected = {
    precheckId: target.precheckId,
    evalReportId: target.evalReportId ?? "",
    evidenceSha256: target.environmentEvidenceSha256 ?? "",
  };
  try {
    buildEnvironmentConfirmation(target, selected);
    environmentConfirmation.value = selected;
  } catch {
    environmentConfirmation.value = null;
  }
}

const canCommit = computed(() => {
  const current = precheck.value;
  return !!current?.passed && !precheckStale.value && evalReport.value?.status === "ACCEPTED";
});

async function commitPublish() {
  const current = precheck.value;
  if (!canCommit.value || !current) {
    error.value = "请先完成候选评测与预检";
    return;
  }
  const confirmed = await confirmDanger({
    title: "确认发布候选版本",
    message: [
      `发布对象：智能体 ${value.value.app.name}（${value.value.app.code}）`,
      `候选摘要 digest：${current.candidateSha256}`,
      `草稿修订：r${current.draftRev} · 预检 ${current.precheckId} · 评测报告 ${current.evalReportId || "—"}`,
      "发布后配置快照固定为独立版本，可被业务系统调用。",
    ].join("\n"),
    confirmText: "确认发布",
  });
  if (!confirmed) return;
  busy.value = true;
  error.value = "";
  try {
    const payload: Record<string, unknown> = {
      precheckId: current.precheckId,
      draftRev: current.draftRev,
      candidateSha256: current.candidateSha256,
      idempotencyRequestNo: crypto.randomUUID(),
    };
    // 与发布面板同口径：仅当预检显式要求演示确认时才构造确认载荷（DEMO 但未要求时不发）。
    const needsDemoConfirm = current.publicationTarget === "NON_PRODUCTION"
      && current.evaluationEnvironment === "DEMO"
      && current.environmentConfirmationRequired === true;
    const confirmation = needsDemoConfirm ? buildEnvironmentConfirmation(current, environmentConfirmation.value) : undefined;
    if (confirmation) payload.evaluationEnvironmentConfirmation = confirmation;
    published.value = await api(`/admin/apps/${encodeURIComponent(value.value.app.code)}/publish/commit`, "POST", payload);
    ElMessage.success("发布成功：已进入嵌入片段步骤");
    // ⑦→⑧ 自动推进：发布成功即展示三段嵌入片段（allowedOrigins 预填当前源）。
    step.value = 7;
    if (!value.value.allowedOriginsText && typeof window !== "undefined") {
      value.value.allowedOriginsText = window.location.origin;
    }
  } catch (e: any) {
    if (isGateRejection(e)) {
      gateBlocked.value = { status: e.status, code: e.code, message: e.message, traceId: e.traceId };
      precheckStale.value = true;
      return;
    }
    failure(e, "发布失败");
  } finally {
    busy.value = false;
  }
}

// —— ⑧ 嵌入片段：凭据签发（secret 只展示一次）+ 三段一键复制 ——

async function issueCredential() {
  if (issueBusy.value) return;
  if (!isAdmin.value) {
    error.value = `此步需管理员：集成凭据签发需要 ADMIN 权限。${ADMIN_HANDOVER_NOTE}`;
    return;
  }
  if (!published.value) {
    error.value = "请先在上一步完成发布：凭据签发要求应用存在已发布版本";
    return;
  }
  const biz = value.value.credentialBiz.trim() || value.value.app.code;
  const origins = listOrigins(value.value.allowedOriginsText);
  if (!origins.length) {
    error.value = "请填写宿主前端来源白名单（allowedOrigins，每行一个精确 origin）";
    return;
  }
  issueBusy.value = true;
  error.value = "";
  try {
    const result = await api<any>(
      `/admin/apps/${encodeURIComponent(value.value.app.code)}/integration/credentials`,
      "POST",
      { bizSystemCode: biz, allowedOrigins: origins },
    );
    if (!result || Array.isArray(result) || !result.apiKeyOnce) {
      issuedCredential.value = null;
      error.value = "签发结果不可读（演示环境可能未实现凭据签发）；下方模板将以占位符展示";
      return;
    }
    // 凭证红线：明文只进运行时内存展示一次，不写入向导草稿/localStorage。
    issuedCredential.value = result;
    ElMessage.warning("凭据明文仅此一次展示，请立即复制保存；关闭后无法再次查看");
  } catch (e: any) {
    if (e?.status === 403) error.value = `此步需管理员：当前账号没有凭据签发权限。${ADMIN_HANDOVER_NOTE}`;
    else failure(e, "凭据签发失败");
  } finally {
    issueBusy.value = false;
  }
}

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text);
    ElMessage.success(`已复制${label}`);
  } catch {
    ElMessage.error("复制失败，请手动选择复制");
  }
}

const credentialSummary = computed(() => {
  if (!issuedCredential.value) return "尚未签发：请先签发集成凭据（需管理员）";
  const item = issuedCredential.value;
  return [
    `credentialId：${item.id}`,
    `ApiKey（仅此一次展示）：${item.apiKeyOnce}`,
    `业务系统编码：${item.bizSystemCode ?? value.value.credentialBiz}`,
    `allowedOrigins：${(item.allowedOrigins ?? []).join("、") || "—"}`,
    "（secret 不落任何本地存储；此文本关闭后不可恢复）",
  ].join("\n");
});

const proxyTemplate = computed(() => buildTicketProxyTemplate(embedContext.value));
const embedHtml = computed(() => buildHostEmbedHtml(embedContext.value));
/** 一键复制全部片段（凭据摘要+出票代理+嵌入 HTML），为 U04-01 步数口径收敛为一次复制动作。 */
const allSnippets = computed(() =>
  ["【1. 集成凭据签发结果】", credentialSummary.value, "", "【2. 宿主后端出票代理】", proxyTemplate.value, "", "【3. 宿主前端嵌入 HTML】", embedHtml.value].join("\n"),
);
async function copyAllSnippets() {
  await copyText(allSnippets.value, "全部片段（凭据/代理/嵌入）");
}

// —— 向导推进：每步放行条件 + 草稿续接 ——

async function next() {
  error.value = "";
  if (step.value === 0 && !preview.value) {
    error.value = "请先解析预览接口文档";
    return;
  }
  if (step.value === 1) {
    toContracts();
    return;
  }
  if (step.value === 2) {
    // ③→④ 合并执行：本地预检 + 批量创建；失败留在③逐操作显示原因（可修后再点）。
    if (!value.value.baseUrl.trim()) {
      error.value = "请填写服务基础地址（baseUrl）";
      return;
    }
    const reasons = validateContracts();
    if (reasons.length) {
      draftCreateReasons.value = reasons;
      error.value = `契约预检未通过（${reasons[0].op}：${reasons[0].message}）；请在上方修正后继续`;
      return;
    }
    await createDrafts();
    if (!value.value.createdDrafts.length) return;
    step.value = 3;
    return;
  }
  if (step.value === 3) {
    if (!value.value.createdDrafts.length) {
      error.value = "请先创建技能草稿";
      return;
    }
    // ④→⑤：进入验收步即自动选型+自检+逐技能验收（autoStartAcceptance 接管）。
    step.value = 4;
    void autoStartAcceptance();
    return;
  }
  if (step.value === 5) {
    if (!appSaved.value) {
      error.value = "请先保存应用与配置（含提示词绑定）";
      return;
    }
    buildSkeleton();
  }
  if (step.value === 6 && !published.value) {
    error.value = "请先完成评测并通过发布确认";
    return;
  }
  if (step.value === 6) {
    step.value = 7;
    if (!value.value.allowedOriginsText && typeof window !== "undefined") {
      value.value.allowedOriginsText = window.location.origin;
    }
    return;
  }
  step.value++;
}

/**
 * ⑤技能验收自动跑：进入本步默认选中第一个模型条目并自动自检，通过后自动开始逐技能
 * 验收；全部通过后自动放行下一步（卡面"全部成功才放行"；条目可手动更换重跑）。
 * 空态指引（F07）：无模型条目时不盲跑，显示登记指引。
 */
async function autoStartAcceptance() {
  await loadModelEntries();
  if (!value.value.modelEntryId && modelEntries.value.length) {
    value.value.modelEntryId = String(modelEntries.value[0].id);
  }
  if (!selectedEntry.value) return;
  await runSelfTest();
  if (!selfTest.value?.ok) return;
  await runAcceptanceAll();
  if (acceptanceCleared.value && passedSkills.value.length) {
    value.value.boundSkills = passedSkills.value.map((draft) => ({ code: draft.code, version: draft.version }));
    step.value = 5;
  }
}

function prev() {
  error.value = "";
  step.value--;
}

async function finish() {
  wizardRef.value?.clearDraft();
  // 凭证红线：完成/关闭即清内存明文。
  issuedCredential.value = null;
  emit("finished", value.value.app.code);
  emit("close");
}

/** 草稿恢复：同步回放全部状态（emit 处理器内不做 await，避免恢复过程中断组件更新队列）；
 * 预览重解析等网络动作排在恢复之后的微任务里执行。 */
function applyDraft(payload: { value: unknown; step: number }) {
  const restored = { ...emptyQuickBuildValue(), ...(payload.value as QuickBuildValue) };
  // 部分草稿形状兜底：契约卡与执行属性缺失时补空形，恢复渲染不中断。
  restored.forms = (restored.forms ?? []).map((form) => ({
    ...form,
    execution: { readonly: false, sideEffect: false, idempotent: false, cancellable: false, ...(form?.execution ?? {}) },
    attributes: form?.attributes ?? [],
    errors: form?.errors ?? [],
  }));
  restored.boundSkills = restored.boundSkills ?? [];
  restored.createdDrafts = restored.createdDrafts ?? [];
  restored.skeleton = restored.skeleton ?? [];
  // 同文档回填不触发预览失效（保留草稿中的勾选与步骤）。
  lastPreviewDocument.value = restored.document;
  value.value = restored;
  step.value = payload.step;
  appSaved.value = !!restored.app.code && payload.step >= 5;
  // 预览结果属运行时态：恢复后文档在而预览失，自动重新解析并优先沿用草稿勾选。
  const restoredSelected = restored.selectedOps;
  if (restored.document && !preview.value) {
    void (async () => {
      await inspect();
      if (restoredSelected.length && operations.value.length) {
        value.value.selectedOps = restoredSelected.filter((id) =>
          operations.value.some((op) => op.operationId === id && op.supported),
        );
      }
    })();
  }
  // 草稿续接（卡面"状态与续接"）：按 documentSha256 关联回显已建技能草稿，从④起续接。
  void refreshRelatedDrafts();
  if (payload.step >= 4) void loadModelEntries();
}
</script>

<template>
  <div class="quick-build" aria-label="从接口文档构建">
    <Wizard
      ref="wizardRef"
      v-model:step="step"
      :steps="steps"
      :model-value="value"
      draft-key="quick-build-wizard"
      :draft-rev="1"
      finish-text="完成构建"
      :busy="busy"
      @next="next"
      @prev="prev"
      @finish="finish"
      @restore="applyDraft"
    >
      <!-- ① 提供 OpenAPI -->
      <template v-if="step === 0">
        <p class="muted">支持 OpenAPI 3.0 JSON/YAML 安全子集，最大 1 MiB。上传或粘贴后点击「解析预览」。</p>
        <el-form-item label="接口文档文件">
          <el-upload
            drag
            :auto-upload="false"
            :show-file-list="false"
            accept=".json,.yaml,.yml,application/json,application/yaml,text/yaml"
            :on-change="onFileChange"
            :disabled="busy"
          >
            <div class="upload-hint">
              <strong>拖拽或点击选择本地 JSON/YAML 文件</strong>
              <p class="muted">{{ uploadFileName ? `已选择：${uploadFileName}` : "选择后自动填充到下方文本框，可继续编辑" }}</p>
            </div>
          </el-upload>
        </el-form-item>
        <el-form-item label="OpenAPI 文档文本" required>
          <el-input
            v-model="value.document"
            type="textarea"
            :rows="8"
            aria-label="OpenAPI 文档文本"
            :disabled="busy"
            placeholder="粘贴 OpenAPI 3.0 JSON 或 YAML 文档（粘贴后自动解析预览）"
            @paste="onDocumentPaste"
          />
        </el-form-item>
        <el-button type="primary" :loading="busy" @click="inspect">{{ preview ? "重新解析预览" : "解析预览" }}</el-button>
        <template v-if="preview">
          <el-alert
            :title="`已解析 ${operations.length} 个操作${value.documentSha256 ? `，文档指纹 ${value.documentSha256.slice(0, 12)}…` : ''}`"
            type="success"
            :closable="false"
            show-icon
            class="step-note"
          />
          <p v-for="(warning, index) in preview.warnings" :key="index" class="muted">{{ diagnostic(warning) }}</p>
        </template>
        <ErrorMessage :error="error" />
      </template>

      <!-- ② 勾选操作 -->
      <template v-else-if="step === 1">
        <p class="muted">
          勾选要导入的操作（已默认勾选全部支持项）。只读预填规则：GET→只读；非 GET→声明副作用并将走审批确认链。
        </p>
        <article v-for="op in operations" :key="op.operationId" class="operation-card" :class="{ disabled: !op.supported }">
          <el-checkbox-group v-model="value.selectedOps">
            <el-checkbox :value="op.operationId" :disabled="!op.supported">
              <strong>{{ op.method }} {{ op.path }}</strong>
              <span class="muted op-id"> · {{ op.operationId }}</span>
            </el-checkbox>
          </el-checkbox-group>
          <div class="op-badges">
            <el-tag :type="op.supported ? 'success' : 'info'" size="small">{{ op.supported ? "支持导入" : "不支持导入" }}</el-tag>
            <el-tag v-if="op.requiresAuth" type="warning" size="small">需要 {{ importAuthLabel(op) }} 认证</el-tag>
            <el-tag :type="op.method.toUpperCase() === 'GET' ? 'info' : 'warning'" size="small">
              {{ op.method.toUpperCase() === "GET" ? "将预填为只读" : "将预填为副作用（走审批确认链）" }}
            </el-tag>
          </div>
          <p v-for="(item, index) in op.diagnostics" :key="index" class="diagnostic">{{ diagnostic(item) }}</p>
          <el-alert
            v-if="needsAdmin(op) && value.selectedOps.includes(op.operationId)"
            :title="`此步需管理员：${op.operationId} 要求 ${importAuthLabel(op)} 认证引用。`"
            :description="ADMIN_HANDOVER_NOTE"
            type="warning"
            :closable="false"
            show-icon
            class="step-note"
          />
          <details v-if="op.supported">
            <summary>查看输入 / 输出 Schema（只读）</summary>
            <pre>{{ JSON.stringify({ inputSchema: op.inputSchema, outputSchema: op.outputSchema }, null, 2) }}</pre>
          </details>
        </article>
        <ErrorMessage :error="error" />
      </template>

      <!-- ③ 批量补契约 -->
      <template v-else-if="step === 2">
        <p class="muted">每个操作生成一个技能草稿。编码/名称/职责已按文档预填，可逐项修改；输入/输出与映射由文档确定。</p>
        <el-form-item label="服务基础地址（baseUrl）" required>
          <el-input
            v-model="value.baseUrl"
            aria-label="服务基础地址"
            placeholder="填写实际 HTTP(S) 基础地址，不含操作路径"
            :disabled="busy"
          />
        </el-form-item>
        <el-collapse class="contract-collapse">
          <el-collapse-item
            v-for="(form, index) in value.forms"
            :key="form.operationId"
            :name="form.operationId"
          >
            <template #title>
              <strong>{{ opByForm(form.operationId)?.method }} {{ opByForm(form.operationId)?.path }}</strong>
              <span class="muted"> · {{ form.operationId }}</span>
            </template>
            <el-alert
              v-if="form.execution?.sideEffect"
              title="该操作声明了副作用：发布后运行将走审批确认链（写操作确认角色可修改）。"
              type="warning"
              :closable="false"
              show-icon
              class="step-note"
            />
            <SchemaForm
              v-model="value.forms[index]"
              :schema="CONTRACT_FORM_SCHEMA"
              :label="`契约：${form.operationId}`"
              root-hint="与既有 OpenAPI 导入第二步字段一致，仅呈现方式表单化。"
            />
            <el-alert
              v-if="opByForm(form.operationId) && opByForm(form.operationId)?.requiresAuth && !isAdmin"
              :title="`此步需管理员：${form.operationId} 要求 ${importAuthLabel(opByForm(form.operationId))} 认证引用（认证引用仅管理员可配置）。`"
              :description="ADMIN_HANDOVER_NOTE"
              type="warning"
              :closable="false"
              show-icon
              class="step-note"
            />
            <p v-else-if="opByForm(form.operationId)?.requiresAuth && !isAdmin" class="muted">
              认证引用仅管理员可配置；需要认证时请管理员接手后继续。
            </p>
          </el-collapse-item>
        </el-collapse>
        <div v-for="reason in draftCreateReasons" :key="'c' + reason.op + reason.message" class="fail-reason" role="alert">
          <strong>{{ reason.op }}</strong>：{{ reason.message }}
        </div>
        <ErrorMessage :error="error" />
      </template>

      <!-- ④ 创建技能草稿 -->
      <template v-else-if="step === 3">
        <p class="muted">批量创建技能草稿（状态 DRAFT）。失败会逐操作列出原因，可返回上一步修正。</p>
        <ul class="draft-list">
          <li v-for="form in value.forms" :key="form.operationId">
            <strong>{{ form.name || form.code }}</strong>
            <span class="muted"> · {{ form.code }} · {{ opByForm(form.operationId)?.method }} {{ opByForm(form.operationId)?.path }}</span>
          </li>
        </ul>
        <el-button type="primary" :loading="busy" :disabled="!!value.createdDrafts.length" @click="createDrafts">
          {{ value.createdDrafts.length ? "草稿已创建" : `创建 ${value.forms.length} 个草稿` }}
        </el-button>
        <el-alert
          v-if="relatedDrafts.length && !value.createdDrafts.length"
          :title="`检测到本文档此前已导入 ${relatedDrafts.length} 个技能草稿（按文档指纹关联），已回显并续接。`"
          type="info"
          :closable="false"
          show-icon
          class="step-note"
        />
        <div v-for="reason in draftCreateReasons" :key="reason.op + reason.message" class="fail-reason" role="alert">
          <strong>{{ reason.op }}</strong>：{{ reason.message }}
        </div>
        <p v-for="(warning, index) in draftWarnings" :key="'w' + index" class="muted">{{ warning }}</p>
        <div v-if="value.createdDrafts.length" class="draft-result">
          <el-alert title="导入成功，已创建技能草稿（DRAFT）" type="success" :closable="false" show-icon />
          <div v-for="draft in value.createdDrafts" :key="draft.code" class="draft-row">
            <strong>{{ draft.name }}</strong>
            <span class="muted"> · {{ draft.code }} · v{{ draft.version }} · {{ dictValue("resource.status", draft.status) }}</span>
          </div>
          <p class="muted">草稿尚未发布；下一步将逐技能运行连接测试与选型验收。</p>
        </div>
        <ErrorMessage :error="error" />
      </template>

      <!-- ⑤ 技能验收自动跑 -->
      <template v-else-if="step === 4">
        <template v-if="!modelEntriesLoading && !modelEntries.length">
          <EmptyState
            variant="create"
            description="还没有可用的模型条目：选型验收需要先登记真实模型。请先到「模型管理」登记模型条目并自检，再回来继续。"
            action-text="刷新模型条目"
            @action="loadModelEntries"
          />
        </template>
        <template v-else>
          <p class="muted">选型模型在本步开头确定（应用配置将沿用）。逐技能顺序运行连接测试→选型验收；全部通过（或显式跳过）才放行下一步。</p>
          <el-form-item label="推理模型条目（先自检，通过后才开始验收）">
            <div class="model-row">
              <el-select
                v-model="value.modelEntryId"
                filterable
                placeholder="选择模型条目"
                aria-label="推理模型条目"
                :disabled="acceptBusy"
                @change="selfTest = null"
              >
                <el-option
                  v-for="entry in modelEntries"
                  :key="entry.id"
                  :value="String(entry.id)"
                  :label="entry.displayName || entry.modelName || String(entry.id)"
                />
              </el-select>
              <el-button :loading="selfTestBusy" :disabled="!selectedEntry || acceptBusy" @click="runSelfTest">自检</el-button>
            </div>
          </el-form-item>
          <p v-if="selfTest" :class="['self-test', selfTest.ok ? 'ok' : 'fail']" role="status">{{ selfTest.text }}</p>
          <el-button
            type="primary"
            :loading="acceptBusy"
            :disabled="!selectedEntry || !selfTest?.ok || !value.createdDrafts.length"
            @click="runAcceptanceAll"
          >
            {{ acceptBusy ? "验收进行中…" : "开始验收" }}
          </el-button>
          <el-button v-if="acceptBusy" @click="abortAcceptance">中止</el-button>
          <el-progress
            v-if="acceptProgress.total"
            :percentage="Math.round((acceptProgress.done / acceptProgress.total) * 100)"
            :status="acceptBusy ? undefined : 'success'"
            class="step-note"
          />
          <el-table v-if="Object.keys(acceptResults).length" :data="value.createdDrafts" class="step-note">
            <el-table-column prop="name" label="技能" min-width="120" />
            <el-table-column prop="code" label="编码" min-width="110" />
            <el-table-column label="连接测试" width="90">
              <template #default="{ row }">
                <span v-if="acceptResults[row.code]">{{ acceptResults[row.code].connection ? "失败" : "通过" }}</span>
                <span v-else class="muted">待验收</span>
              </template>
            </el-table-column>
            <el-table-column label="选型验收" width="90">
              <template #default="{ row }">
                <span v-if="acceptResults[row.code]">{{ acceptResults[row.code].passed ? "通过" : acceptResults[row.code].skipped ? "已跳过" : "失败" }}</span>
                <span v-else class="muted">待验收</span>
              </template>
            </el-table-column>
            <el-table-column label="原因与处置" min-width="200">
              <template #default="{ row }">
                <template v-if="acceptResults[row.code]">
                  <p v-if="acceptResults[row.code].reason" class="diagnostic">{{ acceptResults[row.code].reason }}</p>
                  <div v-if="!acceptResults[row.code].passed && !acceptBusy" class="accept-actions">
                    <el-button size="small" :disabled="acceptBusy" @click="retrySkill(row)">重试</el-button>
                    <el-button v-if="!acceptResults[row.code].skipped" size="small" @click="skipSkill(row)">跳过</el-button>
                  </div>
                </template>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
          </el-table>
          <p class="muted step-note">验收问法可改（帮助模型正确选中技能）：</p>
          <div v-for="draft in value.createdDrafts" :key="draft.code + '-q'" class="question-row">
            <span class="muted question-code">{{ draft.code }}</span>
            <el-input v-model="acceptQuestions[draft.code]" :placeholder="questionFor(draft)" :disabled="acceptBusy" />
          </div>
          <ErrorMessage :error="error" />
        </template>
      </template>

      <!-- ⑥ 应用配置 -->
      <template v-else-if="step === 5">
        <p class="muted">创建智能体并保存对话配置：模型、技能绑定（精确版本）与系统提示词。提示词由向导按技能职责自动生成，人工确认后才保存。</p>
        <div class="app-fields">
          <el-form-item label="智能体名称" required>
            <el-input v-model="value.app.name" aria-label="智能体名称" />
          </el-form-item>
          <el-form-item label="智能体编码" required>
            <el-input v-model="value.app.code" aria-label="智能体编码" :disabled="appSaved" placeholder="kebab-case，如 gsa-situation-assistant" />
          </el-form-item>
        </div>
        <el-form-item label="说明">
          <el-input v-model="value.app.description" type="textarea" :rows="2" aria-label="智能体说明" />
        </el-form-item>
        <el-form-item label="推理模型条目">
          <el-select v-model="value.modelEntryId" filterable aria-label="应用推理模型" placeholder="选择模型条目">
            <el-option
              v-for="entry in modelEntries"
              :key="entry.id"
              :value="String(entry.id)"
              :label="entry.displayName || entry.modelName || String(entry.id)"
            />
          </el-select>
          <p v-if="selfTest?.ok" class="muted">已自检：{{ selfTest.text }}</p>
        </el-form-item>
        <el-form-item label="绑定技能（全部新技能精确版本，可去勾）">
          <el-checkbox-group v-model="boundCodes" class="bind-list">
            <el-checkbox v-for="draft in effectiveSkills" :key="draft.code" :value="draft.code">
              {{ draft.name }} · {{ draft.code }} @ v{{ draft.version }}
            </el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <section class="prompt-section" aria-label="系统提示词自动生成">
          <h3>系统提示词（自动生成并绑定）</h3>
          <p class="muted">将已绑技能职责清单汇总为生成说明；可选粘贴业务说明（软件说明文档摘录）补充背景。生成结果为草稿，人工确认后才保存。</p>
          <el-form-item label="业务说明（可选）">
            <el-input
              v-model="value.businessNotes"
              type="textarea"
              :rows="3"
              maxlength="3000"
              show-word-limit
              aria-label="软件或业务说明"
              placeholder="描述业务对象、日常任务、已有能力、权限限制或期望输出。"
            />
          </el-form-item>
          <div class="starter-actions">
            <el-button type="primary" plain :loading="generating" :disabled="generating" @click="generatePrompt">
              确认说明可对外发送并生成草稿
            </el-button>
          </div>
          <ErrorMessage :error="generationError" />
          <details class="prompt-source" :open="!!value.promptProvenance">
            <summary>生成说明预览（留痕于草稿备注）</summary>
            <pre>{{ promptDescription }}</pre>
            <p v-if="value.promptProvenance" class="muted">{{ value.promptProvenance }}</p>
          </details>
          <el-form-item label="提示词草稿（可编辑，确认后保存）">
            <el-input
              v-model="value.promptContent"
              type="textarea"
              :rows="8"
              aria-label="系统提示词草稿"
              placeholder="生成或手动填写；保存应用时按所选落位保存。"
            />
          </el-form-item>
          <el-form-item label="落位方式">
            <el-radio-group v-model="value.promptScope">
              <el-radio-button value="INLINE">内联系统提示词（随应用配置保存）</el-radio-button>
              <el-radio-button value="TEMPLATE">发布为模板（可复用、可版本化）</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item v-if="value.promptScope === 'TEMPLATE'" label="模板编码">
            <el-input v-model="value.promptTemplateCode" aria-label="模板编码" maxlength="64" />
          </el-form-item>
          <el-button :disabled="!value.promptContent.trim()" @click="confirmPrompt">确认采用该提示词</el-button>
        </section>
        <ErrorMessage :error="error" />
        <el-button type="primary" :loading="busy" class="step-note" @click="saveApp">
          {{ appSaved ? "应用已保存（可更新配置）" : "保存应用与配置" }}
        </el-button>
      </template>

      <!-- ⑦ 评测与发布 -->
      <template v-else-if="step === 6">
        <p class="muted">评测骨架自动生成：每技能 1 正例（入参由 inputSchema 合成，断言=SCHEMA 绑 outputSchema）。不可合成的用例跳过并标注「需人工补用例」，不阻断发布链。</p>
        <el-button :disabled="evalBusy" @click="buildSkeleton">{{ skeletonReady ? "重新生成评测骨架" : "生成评测骨架" }}</el-button>
        <el-table v-if="skeletonReady" :data="value.skeleton" class="step-note">
          <el-table-column prop="skillName" label="技能" min-width="110" />
          <el-table-column label="问法（可改）" min-width="200">
            <template #default="{ $index }">
              <el-input
                v-if="value.skeleton[$index] && !value.skeleton[$index].skipped"
                v-model="value.skeleton[$index].question"
                size="small"
                :disabled="evalBusy"
              />
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="断言" width="130">
            <template #default="{ row }">{{ row.skipped ? "—" : `${row.assertion} 绑 outputSchema` }}</template>
          </el-table-column>
          <el-table-column label="状态" min-width="170">
            <template #default="{ row }">
              <el-tag v-if="row.skipped" type="warning" size="small">需人工补用例</el-tag>
              <el-tag v-else type="success" size="small">可自动生成</el-tag>
              <p v-if="row.skipReason" class="diagnostic">{{ row.skipReason }}</p>
            </template>
          </el-table-column>
        </el-table>
        <template v-if="skeletonReady">
          <el-form-item label="数据集版本" class="step-note">
            <el-input v-model="value.datasetVersion" aria-label="数据集版本" :disabled="evalBusy" />
          </el-form-item>
          <el-button type="primary" :loading="evalBusy" @click="runEvaluationAndPrecheck">
            {{ evalBusy ? "自动评测进行中…" : "建数据集并自动评测、预检" }}
          </el-button>
          <p v-if="evalNotice" class="muted" role="status">{{ evalNotice }}</p>
          <ErrorMessage :error="error" />
          <template v-if="evalReport">
            <h3 class="step-note">评测报告（{{ evalReport.status === "ACCEPTED" ? "已通过" : evalReport.status === "REJECTED" ? "未通过" : evalReport.status }}）</h3>
            <el-table :data="evalReport.results || []" class="step-note">
              <el-table-column prop="caseId" label="用例" width="150" />
              <el-table-column label="结果" width="90">
                <template #default="{ row }">
                  <span :class="row.passed ? 'pass-text' : 'fail-text'">{{ row.passed ? "通过" : "失败" }}</span>
                </template>
              </el-table-column>
              <el-table-column label="断言差异" min-width="240">
                <template #default="{ row }">
                  <pre v-if="!row.passed" class="diff-pre">{{ JSON.stringify(row.difference ?? row.expected ?? row.observed ?? row, null, 2) }}</pre>
                  <span v-else class="muted">—</span>
                </template>
              </el-table-column>
            </el-table>
          </template>
          <div v-if="gateBlocked" class="fail-reason" role="alert">
            发布被评测门禁拦截（{{ gateBlocked.code }}）：{{ gateBlocked.message }}。评测失败项见上方报告，可返回上一步改提示词后重跑。
          </div>
          <template v-if="precheck">
            <h3 class="step-note">预检结果（{{ precheck.passed ? "已通过" : "未通过" }}）</h3>
            <el-table :data="precheck.report?.checks || []" class="step-note">
              <el-table-column prop="group" label="检查组" min-width="150" />
              <el-table-column prop="result" label="结果" width="90" />
              <el-table-column prop="detail" label="说明" min-width="220" />
            </el-table>
            <el-button type="primary" :disabled="!canCommit || busy" :loading="busy" class="step-note" @click="commitPublish">确认发布</el-button>
          </template>
          <el-alert
            v-if="published"
            :title="`已发布${published?.currentVersionNo ? '：v' + published.currentVersionNo : ''}，可进入下一步生成嵌入片段。`"
            type="success"
            :closable="false"
            show-icon
            class="step-note"
          />
        </template>
      </template>

      <!-- ⑧ 嵌入片段 -->
      <template v-else-if="step === 7">
        <p class="muted">三段一键复制：集成凭据签发结果、宿主后端出票代理模板、宿主前端嵌入 HTML。凭据明文只展示一次，不落任何本地存储。</p>
        <section class="embed-section" aria-label="集成凭据签发">
          <h3>1. 集成凭据签发</h3>
          <el-alert
            v-if="!isAdmin"
            title="此步需管理员：集成凭据签发需要 ADMIN 权限。"
            :description="ADMIN_HANDOVER_NOTE"
            type="warning"
            :closable="false"
            show-icon
          />
          <div class="credential-form">
            <el-form-item label="业务系统编码">
              <el-input v-model="value.credentialBiz" :placeholder="value.app.code || 'host-biz-system'" :disabled="issueBusy || !isAdmin" />
            </el-form-item>
            <el-form-item label="宿主前端来源白名单（每行一个精确 origin）">
              <el-input
                v-model="value.allowedOriginsText"
                type="textarea"
                :rows="2"
                placeholder="https://host.example.com"
                :disabled="issueBusy || !isAdmin"
              />
            </el-form-item>
            <el-button type="primary" :loading="issueBusy" :disabled="!isAdmin || !!issuedCredential" @click="issueCredential">
              {{ issuedCredential ? "已签发" : "签发集成凭据" }}
            </el-button>
          </div>
          <ErrorMessage :error="error" />
          <template v-if="issuedCredential">
            <p class="muted">以下明文仅此一次展示（签发响应原样），关闭向导后不可恢复：</p>
            <pre class="credential-once">{{ credentialSummary }}</pre>
            <el-button size="small" @click="copyText(issuedCredential.apiKeyOnce, 'ApiKey')">复制 ApiKey</el-button>
          </template>
        </section>
        <section class="embed-section" aria-label="出票代理模板">
          <h3>2. 宿主后端出票代理（约 50 行，占位符已按本应用填好）</h3>
          <p class="muted">凭据只保存在宿主后端环境变量；allowedOrigins 需含宿主前端地址（精确 origin），否则出票 403。</p>
          <pre class="snippet">{{ proxyTemplate }}</pre>
          <el-button size="small" @click="copyText(proxyTemplate, '出票代理模板')">一键复制</el-button>
        </section>
        <section class="embed-section" aria-label="嵌入 HTML">
          <h3>3. 宿主前端嵌入 HTML（assistant.js script + init）</h3>
          <p class="muted">allowedOrigins 需包含宿主前端地址（精确 origin，含协议与端口）；嵌入后即可在宿主页面完成一轮对话。</p>
          <pre class="snippet">{{ embedHtml }}</pre>
          <el-button size="small" @click="copyText(embedHtml, '嵌入 HTML')">一键复制</el-button>
        </section>
        <div class="copy-all-row">
          <el-button type="primary" @click="copyAllSnippets">一键复制全部片段（凭据/出票代理/嵌入 HTML）</el-button>
        </div>
      </template>
    </Wizard>
  </div>
</template>

<style scoped>
.quick-build {
  width: 100%;
}
.muted {
  color: var(--muted, #909399);
  font-size: var(--text-meta, 13px);
  line-height: 1.5;
}
.step-note {
  margin-top: var(--sp-3, 0.75rem);
}
.upload-hint {
  padding: var(--sp-2, 0.5rem) var(--sp-3, 0.75rem);
}
.operation-card {
  border: 1px solid var(--line, #dcdfe6);
  border-radius: var(--radius, 6px);
  padding: var(--sp-3, 0.75rem);
  margin: var(--sp-2, 0.5rem) 0;
}
.operation-card.disabled {
  opacity: 0.7;
}
.operation-card :deep(.el-checkbox) {
  max-width: 100%;
  height: auto;
  white-space: normal;
}
.op-id {
  overflow-wrap: anywhere;
}
.op-badges {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-2, 0.5rem);
  margin-top: var(--sp-1, 0.25rem);
}
.diagnostic {
  color: var(--st-suspend-text, #909399);
  overflow-wrap: anywhere;
  font-size: var(--text-meta, 13px);
}
.contract-collapse {
  width: 100%;
}
.draft-list {
  margin: var(--sp-2, 0.5rem) 0;
  padding-left: 1.25rem;
}
.draft-result,
.fail-reason {
  margin-top: var(--sp-3, 0.75rem);
}
.draft-row {
  margin-top: var(--sp-1, 0.25rem);
}
.fail-reason {
  border: 1px solid color-mix(in srgb, var(--st-fail, #f56c6c) 45%, transparent);
  background: color-mix(in srgb, var(--st-fail, #f56c6c) 8%, var(--surface, #fff));
  border-radius: var(--radius, 6px);
  padding: var(--sp-2, 0.5rem) var(--sp-3, 0.75rem);
  overflow-wrap: anywhere;
}
.model-row {
  display: flex;
  gap: var(--sp-2, 0.5rem);
  width: 100%;
}
.self-test.ok {
  color: var(--st-pass-text, #52975d);
}
.self-test.fail {
  color: var(--st-fail-text, #c45656);
}
.accept-actions {
  display: flex;
  gap: var(--sp-2, 0.5rem);
  margin-top: var(--sp-1, 0.25rem);
}
.question-row {
  display: flex;
  align-items: center;
  gap: var(--sp-2, 0.5rem);
  margin-top: var(--sp-1, 0.25rem);
}
.question-row .el-input {
  flex: 1;
}
.question-code {
  flex-basis: 9rem;
  overflow-wrap: anywhere;
}
.app-fields {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 var(--sp-4, 1rem);
}
.bind-list {
  display: flex;
  flex-direction: column;
  gap: var(--sp-1, 0.25rem);
}
.prompt-section {
  border: 1px solid var(--line, #dcdfe6);
  border-radius: var(--radius, 6px);
  padding: var(--sp-3, 0.75rem);
  margin-top: var(--sp-3, 0.75rem);
}
.prompt-section h3 {
  margin: 0 0 var(--sp-2, 0.5rem);
  font-size: 1rem;
}
.starter-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--sp-3, 0.75rem);
  margin-bottom: var(--sp-2, 0.5rem);
}
.prompt-source pre {
  max-height: 14rem;
  overflow: auto;
  background: var(--surface-2, #f5f7fa);
  border-radius: var(--radius, 6px);
  padding: var(--sp-2, 0.5rem);
  font-size: var(--text-meta, 12px);
}
.diff-pre,
.snippet,
.credential-once,
.prompt-source pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.diff-pre {
  max-height: 10rem;
  overflow: auto;
  margin: 0;
  font-size: var(--text-meta, 12px);
}
.snippet,
.credential-once {
  max-height: 24rem;
  overflow: auto;
  background: var(--surface-2, #f5f7fa);
  border-radius: var(--radius, 6px);
  padding: var(--sp-3, 0.75rem);
  font-size: var(--text-meta, 12px);
}
.credential-once {
  border: 1px solid color-mix(in srgb, var(--st-warn, #e6a23c) 45%, transparent);
}
.embed-section {
  margin-top: var(--sp-4, 1rem);
}
.copy-all-row {
  margin-top: var(--sp-3, 0.75rem);
}
.embed-section h3 {
  margin: 0 0 var(--sp-2, 0.5rem);
  font-size: 1rem;
}
.pass-text {
  color: var(--st-pass-text, #52975d);
}
.fail-text {
  color: var(--st-fail-text, #c45656);
}
@media (max-width: 600px) {
  .app-fields {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
