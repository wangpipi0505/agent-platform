<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import ErrorMessage from "../../../../shared/components/ErrorMessage.vue";
import EmptyState from "../../../../shared/components/EmptyState.vue";
import { useApi, useAuth } from "../../../../shared/api";
import { confirmDanger } from "../../../../shared/components/DangerConfirm";
import { useUnsavedChanges } from "../../../../shared/useUnsavedChanges";
import { displayTime, statusLabel } from "./resource-format";
import {
  promptVariableTypes,
  promptTrialInputs,
  type PromptVariable,
} from "./prompt-template-form";
// U10（提示词模板管理补全）：kind="template" 时本面板承载模板工作台
// （编辑正文/试渲染/版本对比/版本与发布四分区），替代原只读查看；
// 其余资源页（Skills/Apps/Providers/Entries/ModelManagement/Audit/Evaluations）
// 不传 kind，走原通用展示分支，行为不变。
import { EditorView, basicSetup } from "codemirror";
import { EditorState, RangeSetBuilder } from "@codemirror/state";
import { Decoration, ViewPlugin, type DecorationSet, type ViewUpdate } from "@codemirror/view";

const props = defineProps<{ detail: any; kind?: "template"; focusSection?: string }>();
const isTemplate = computed(() => props.kind === "template");
const api = useApi();
const auth = useAuth();
const canEdit = computed(() => auth.can("edit"));

/* ===================== U10 模板工作台（kind="template" 专属） ===================== */

interface TemplateVersionRow {
  code: string;
  versionNo: number;
  /** 服务端历史行可能只带 version 字段（与 versionNo 二选一）。 */
  version?: number;
  status: string;
  content?: string;
  variables?: PromptVariable[];
  outputContract?: unknown;
  sha256?: string;
}

const base = () => `/admin/prompt-templates/${encodeURIComponent(String(props.detail?.code ?? ""))}`;
const busy = ref(false);
const error = ref("");
const versions = ref<TemplateVersionRow[]>([]);
const selected = ref<number>();
const activeSection = ref("edit");
const referencesUnavailable = ref(false);

const selectedVersion = computed(() =>
  versions.value.find((row) => row.versionNo === selected.value),
);

// —— 正文编辑状态（服务端返回即基线；保存成功后复位 dirty） ——
const content = ref("");
const contentBaseline = ref("");
const variables = ref<PromptVariable[]>([]);
const variablesBaseline = ref("[]");
const contentDirty = computed(() => content.value !== contentBaseline.value);
const variablesDirty = computed(() => JSON.stringify(variables.value) !== variablesBaseline.value);
const workbenchDirty = computed(() => contentDirty.value || variablesDirty.value);
const draftNote = ref("");

// MNT-02 同口径：未保存离开保护（仅模板工作台有编辑面；其余分支恒 clean 不拦截）。
useUnsavedChanges({
  isDirty: () => (isTemplate.value ? workbenchDirty.value : false),
  securityKey: () => auth.token ?? undefined,
  onReset: () => {
    content.value = contentBaseline.value;
    variables.value = JSON.parse(variablesBaseline.value);
  },
});

const placeholderPattern = () => /\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}/g;
function scanPlaceholders(text: string): string[] {
  const names: string[] = [];
  for (const match of text.matchAll(placeholderPattern())) {
    if (!names.includes(match[1])) names.push(match[1]);
  }
  return names;
}
const contentPlaceholders = computed(() => scanPlaceholders(content.value));
const missingPlaceholders = computed(() => {
  const registered = new Set(variables.value.map((item) => String(item.name ?? "").trim()));
  return contentPlaceholders.value.filter((name) => !registered.has(name));
});
// 模板表达式内不能写字面 {{（Vue 插值定界符），占位符串一律经本函数生成。
function formatPlaceholder(name: string) {
  return `{{${name}}}`;
}

function registerMissing() {
  for (const name of missingPlaceholders.value) {
    variables.value.push({ name, type: "string", required: true });
  }
}
function addVariable() {
  variables.value.push({ name: "", type: "string", required: true });
}
function removeVariable(index: number) {
  variables.value.splice(index, 1);
}
function defaultValueText(value: unknown): string {
  if (value == null) return "";
  return typeof value === "string" ? value : JSON.stringify(value);
}
function applyDefaultValue(variable: PromptVariable, raw: string) {
  if (raw === "") {
    delete variable.defaultValue;
    return;
  }
  if (variable.type === "integer") {
    const parsed = Number(raw);
    variable.defaultValue = Number.isInteger(parsed) ? parsed : raw;
    return;
  }
  if (variable.type === "number") {
    const parsed = Number(raw);
    variable.defaultValue = Number.isFinite(parsed) ? parsed : raw;
    return;
  }
  if (variable.type === "boolean") {
    variable.defaultValue = raw === "true";
    return;
  }
  if (variable.type === "object" || variable.type === "array") {
    try {
      variable.defaultValue = JSON.parse(raw);
    } catch {
      variable.defaultValue = raw;
    }
    return;
  }
  variable.defaultValue = raw;
}

// 保存拦截：变量必须先在变量面板登记（防漏配），后端 insert 同判兜底。
function validateForSave(): PromptVariable[] {
  const registered = new Map<string, PromptVariable>();
  for (const item of variables.value) {
    const name = String(item.name ?? "").trim();
    if (!name) throw new Error("变量面板存在未命名的变量行，请补全名称或移除该行");
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(name))
      throw new Error(`变量名「${name}」无效：以英文字母或下划线开头，仅含字母、数字、下划线`);
    if (registered.has(name)) throw new Error(`变量「${name}」重复登记，请检查变量面板`);
    registered.set(name, item);
  }
  const stripped = content.value.replace(placeholderPattern(), "");
  if (stripped.includes("{{") || stripped.includes("}}"))
    throw new Error("变量写法无效，请使用双花括号和英文变量名");
  const missing = contentPlaceholders.value.filter((name) => !registered.has(name));
  if (missing.length)
    throw new Error(
      `正文变量 ${missing.map((name) => `{{${name}}}`).join("、")} 尚未在变量面板登记，请先登记再保存`,
    );
  return variables.value.map((item) => ({ ...item, name: String(item.name).trim() }));
}

let loadGeneration = 0;
async function loadWorkbench() {
  const code = String(props.detail?.code ?? "");
  if (!code) return;
  const generation = ++loadGeneration;
  busy.value = true;
  error.value = "";
  try {
    const rows = await api<TemplateVersionRow[]>(`${base()}/versions`);
    if (generation !== loadGeneration) return;
    versions.value = (Array.isArray(rows) ? rows : [])
      .map((row) => ({ ...row, versionNo: Number(row?.versionNo ?? row?.version) || 0 }))
      .filter((row) => row.versionNo > 0);
    if (!versions.value.some((row) => row.versionNo === selected.value)) {
      selected.value = versions.value[0]?.versionNo;
    }
    syncFromSelected();
    void loadReferences();
    initDiffSelection();
  } catch (e: any) {
    if (generation === loadGeneration && e?.name !== "AbortError")
      error.value = e?.message || "模板版本加载失败，请稍后重试";
  } finally {
    if (generation === loadGeneration) busy.value = false;
  }
}

function syncFromSelected() {
  const row = selectedVersion.value;
  content.value = row?.content ?? "";
  contentBaseline.value = content.value;
  variables.value = (row?.variables ?? []).map((item) => ({ ...item }));
  variablesBaseline.value = JSON.stringify(variables.value);
  initRenderForm();
}

watch(selected, () => {
  syncFromSelected();
});

function focusWorkbenchSection(section: string) {
  if (!isTemplate.value) return;
  if (["edit", "render", "diff", "release"].includes(section)) activeSection.value = section;
}
watch(
  () => props.focusSection,
  (section) => focusWorkbenchSection(String(section ?? "")),
);
watch(
  () => [props.detail?.code, props.kind, auth.token],
  ([code]) => {
    if (!isTemplate.value || !code) return;
    versions.value = [];
    selected.value = undefined;
    draftNote.value = "";
    void loadWorkbench();
  },
  { immediate: true, flush: "sync" },
);

async function saveDraft() {
  if (!canEdit.value || busy.value) return;
  error.value = "";
  let body: Record<string, unknown>;
  try {
    const vars = validateForSave();
    const current = selectedVersion.value;
    body = {
      name: String(props.detail?.name ?? props.detail?.code ?? ""),
      description: String(props.detail?.description ?? ""),
      content: content.value,
      variables: vars,
      ...(current?.outputContract !== undefined
        ? { outputContract: current.outputContract }
        : {}),
    };
  } catch (e: any) {
    error.value = e?.message || "保存前校验未通过";
    return;
  }
  busy.value = true;
  try {
    const created = await api<TemplateVersionRow>(base(), "PUT", body);
    await loadWorkbench();
    if (created?.versionNo) selected.value = Number(created.versionNo);
    ElMessage.success(
      `已保存为新草稿版本${created?.versionNo ? ` v${created.versionNo}` : ""}（历史版本未改动）`,
    );
  } catch (e: any) {
    error.value = e?.message || "保存失败，请稍后重试";
  } finally {
    busy.value = false;
  }
}

// —— 引用计数（应用 config 扫描，只读展示） ——
const apps = ref<any[]>([]);
const templateRefs = computed(() => {
  const code = String(props.detail?.code ?? "");
  const refs: { appCode: string; appName: string; version: number }[] = [];
  for (const app of apps.value) {
    for (const ref of app?.config?.promptRefs ?? []) {
      if (ref?.code === code)
        refs.push({
          appCode: String(app.code ?? ""),
          appName: String(app.name || app.code || ""),
          version: Number(ref.version) || 0,
        });
    }
  }
  return refs;
});
const refAppCount = computed(() => new Set(templateRefs.value.map((ref) => ref.appCode)).size);
function refCountFor(versionNo: number) {
  return templateRefs.value.filter((ref) => ref.version === versionNo).length;
}
function refTitlesFor(versionNo: number) {
  return templateRefs.value
    .filter((ref) => ref.version === versionNo)
    .map((ref) => `${ref.appName}（v${ref.version}）`)
    .join("、");
}
async function loadReferences() {
  referencesUnavailable.value = false;
  try {
    const rows = await api<unknown>("/admin/apps");
    apps.value = Array.isArray(rows) ? rows : [];
  } catch {
    referencesUnavailable.value = true;
  }
}

// —— 试渲染（分区标注 + 留痕） ——
const renderValues = ref<Record<string, unknown>>({});
const renderJsonText = ref<Record<string, string>>({});
const renderResult = ref<{ text: string; tokenCountEstimate?: number }>();
const renderTrail = ref<{ requestedAt: string; request: unknown; response: unknown }>();
function initRenderForm() {
  const row = selectedVersion.value;
  const samples = promptTrialInputs(row?.variables ?? []);
  const values: Record<string, unknown> = {};
  const json: Record<string, string> = {};
  for (const item of row?.variables ?? []) {
    const sample = samples[item.name];
    if (item.type === "object" || item.type === "array") {
      json[item.name] = JSON.stringify(sample ?? (item.type === "array" ? [] : {}), null, 2);
    } else {
      values[item.name] = sample;
    }
  }
  renderValues.value = values;
  renderJsonText.value = json;
  renderResult.value = undefined;
  renderTrail.value = undefined;
}
function buildRenderPayload(): Record<string, unknown> {
  const row = selectedVersion.value;
  const values: Record<string, unknown> = {};
  for (const item of row?.variables ?? []) {
    if (item.type === "object" || item.type === "array") {
      const raw = renderJsonText.value[item.name] ?? "";
      try {
        values[item.name] = JSON.parse(raw);
      } catch {
        throw new Error(`变量 ${item.name} 请填写有效的 JSON`);
      }
    } else {
      values[item.name] = renderValues.value[item.name];
    }
  }
  return values;
}
async function renderSelected() {
  const row = selectedVersion.value;
  if (!row || busy.value) return;
  error.value = "";
  let payload: Record<string, unknown>;
  try {
    payload = buildRenderPayload();
  } catch (e: any) {
    error.value = e?.message || "变量值无效";
    return;
  }
  busy.value = true;
  try {
    const result = await api<any>(`${base()}/versions/${row.versionNo}/render`, "POST", {
      variables: payload,
    });
    const text = String(result?.text ?? result?.rendered ?? "");
    renderResult.value = { text, tokenCountEstimate: result?.tokenCountEstimate };
    renderTrail.value = {
      requestedAt: new Date().toISOString(),
      request: { code: row.code, versionNo: row.versionNo, variables: payload },
      response: result,
    };
  } catch (e: any) {
    error.value = e?.message || "试渲染失败，请稍后重试";
  } finally {
    busy.value = false;
  }
}
/** 模板段分区：固定文本与插值结果逐段标注（值展示与 AppRules.render 同口径）。 */
const renderSegments = computed(() => {
  const row = selectedVersion.value;
  const rows: { kind: "static" | "interp"; text: string; name?: string }[] = [];
  const body = row?.content ?? "";
  let last = 0;
  for (const match of body.matchAll(placeholderPattern())) {
    const index = match.index ?? 0;
    if (index > last) rows.push({ kind: "static", text: body.slice(last, index) });
    const name = match[1];
    rows.push({ kind: "interp", text: interpolationDisplay(name), name });
    last = index + match[0].length;
  }
  if (last < body.length) rows.push({ kind: "static", text: body.slice(last) });
  return rows;
});
function interpolationDisplay(name: string): string {
  const row = selectedVersion.value;
  const item = (row?.variables ?? []).find((variable) => variable.name === name);
  let value: unknown;
  if (item && (item.type === "object" || item.type === "array")) {
    try {
      value = JSON.parse(renderJsonText.value[name] ?? "");
    } catch {
      value = renderJsonText.value[name] ?? "";
    }
  } else {
    value = renderValues.value[name];
  }
  if (value == null) return "（未填）";
  return typeof value === "string" ? value : JSON.stringify(value);
}
async function copyText(text: string, label = "内容") {
  try {
    await navigator.clipboard.writeText(text);
    ElMessage.success(`${label}已复制`);
  } catch {
    ElMessage.error("复制失败，请手动选择文本复制");
  }
}

// —— 版本对比（并排 diff + digest 对照） ——
const diffBase = ref<number>();
const diffTarget = ref<number>();
function initDiffSelection() {
  if (diffBase.value && versions.value.some((row) => row.versionNo === diffBase.value)) return;
  diffBase.value = versions.value[1]?.versionNo ?? versions.value[0]?.versionNo;
  diffTarget.value = versions.value[0]?.versionNo;
}
const diffRows = computed(() => {
  const left = versions.value.find((row) => row.versionNo === diffBase.value);
  const right = versions.value.find((row) => row.versionNo === diffTarget.value);
  if (!left?.content || !right?.content) return [];
  return diffLines(left.content, right.content);
});
const diffChangedCount = computed(
  () => diffRows.value.filter((row) => row.left?.kind !== "same" || row.right?.kind !== "same").length,
);
type DiffSide = { no: number; text: string; kind: "same" | "del" | "add" };
type DiffRow = { left?: DiffSide; right?: DiffSide };
function diffLines(a: string, b: string): DiffRow[] {
  const A = a.split("\n");
  const B = b.split("\n");
  const rows: DiffRow[] = [];
  // 行数过大时退化为顺序对齐（模板正文体量小，LCS 常规可达）。
  if (A.length * B.length > 1_000_000) {
    const length = Math.max(A.length, B.length);
    for (let i = 0; i < length; i++) {
      const left = A[i] === undefined ? undefined : { no: i + 1, text: A[i], kind: "same" as const };
      const right = B[i] === undefined ? undefined : { no: i + 1, text: B[i], kind: "same" as const };
      rows.push({ left, right });
    }
    return rows;
  }
  const dp: number[][] = Array.from({ length: A.length + 1 }, () =>
    new Array<number>(B.length + 1).fill(0),
  );
  for (let i = A.length - 1; i >= 0; i--) {
    for (let j = B.length - 1; j >= 0; j--) {
      dp[i][j] = A[i] === B[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
    }
  }
  let i = 0;
  let j = 0;
  while (i < A.length && j < B.length) {
    if (A[i] === B[j]) {
      rows.push({
        left: { no: i + 1, text: A[i], kind: "same" },
        right: { no: j + 1, text: B[j], kind: "same" },
      });
      i++;
      j++;
    } else if (dp[i + 1][j] >= dp[i][j + 1]) {
      rows.push({ left: { no: i + 1, text: A[i], kind: "del" } });
      i++;
    } else {
      rows.push({ right: { no: j + 1, text: B[j], kind: "add" } });
      j++;
    }
  }
  while (i < A.length) {
    rows.push({ left: { no: i + 1, text: A[i], kind: "del" } });
    i++;
  }
  while (j < B.length) {
    rows.push({ right: { no: j + 1, text: B[j], kind: "add" } });
    j++;
  }
  return rows;
}
function shortDigest(row?: TemplateVersionRow) {
  const sha = String(row?.sha256 ?? "");
  return sha ? `${sha.slice(0, 16)}…` : "—";
}
function versionLabel(versionNo?: number) {
  if (!versionNo) return "—";
  const row = versions.value.find((item) => item.versionNo === versionNo);
  return `v${versionNo}${row ? ` · ${statusLabel(row.status)}` : ""}`;
}

// —— 发布（既有 publish 门禁；DangerConfirm 显示版本号+digest） ——
async function publishVersion(row: TemplateVersionRow) {
  if (busy.value || row.status !== "DRAFT") return;
  const digest = row.sha256 ? String(row.sha256) : "（服务端未返回摘要）";
  const confirmed = await confirmDanger({
    title: "发布版本",
    message: `确认发布 ${props.detail?.code ?? ""} v${row.versionNo}？发布后该版本内容不可修改，智能体可引用「模板+该版本」。版本摘要：${digest}`,
    confirmText: "发布",
  });
  if (!confirmed) return;
  busy.value = true;
  error.value = "";
  try {
    await api(`${base()}/versions/${row.versionNo}/publish`, "POST");
    await loadWorkbench();
    ElMessage.success(`已发布 v${row.versionNo}，智能体编排可选择该版本`);
  } catch (e: any) {
    error.value = e?.message || "发布失败，请稍后重试";
  } finally {
    busy.value = false;
  }
}

// —— AI 生成初稿（收编进编辑器；AI 只产草稿→人工确认→走既有门禁） ——
const aiOpen = ref(false);
const aiDescription = ref("");
const aiPublic = ref(false);
const aiBusy = ref(false);
const aiError = ref("");
let aiRequest: AbortController | undefined;
watch(aiDescription, () => (aiPublic.value = false));
onBeforeUnmount(() => aiRequest?.abort());
async function generateAiDraft() {
  if (aiBusy.value || !aiPublic.value || !aiDescription.value.trim()) return;
  if (contentDirty.value) {
    const discard = await confirmDanger({
      title: "覆盖未保存正文",
      message: "AI 生成将替换当前未保存的正文修改，确认继续？",
      confirmText: "替换正文",
    });
    if (!discard) return;
  }
  const active = new AbortController();
  aiRequest = active;
  aiBusy.value = true;
  aiError.value = "";
  try {
    const draft = await api<{ name: string; content: string }>(
      "/admin/prompt-template-drafts/generate",
      "POST",
      { description: aiDescription.value.trim(), dataClassification: "public" },
      active.signal,
    );
    if (typeof draft?.content !== "string" || !draft.content.trim())
      throw new Error("模型未返回可用初稿");
    content.value = draft.content;
    draftNote.value = `初稿由 AI 依据业务说明生成（${displayTime(new Date().toISOString())}）；生成接口 POST /admin/prompt-template-drafts/generate。AI 只产草稿：须经人工确认修改，保存为新草稿版本并发布后才对智能体生效。`;
    ElMessage.success("初稿已生成，请人工确认修改后保存为新草稿版本");
  } catch (e: any) {
    if (!active.signal.aborted) aiError.value = e?.message || "生成初稿失败，请稍后重试";
  } finally {
    if (aiRequest === active) {
      aiRequest = undefined;
      aiBusy.value = false;
    }
  }
}

// —— 正文 CodeMirror（{{var}} 高亮可选标注） ——
const editorHost = ref<HTMLElement>();
let editorView: EditorView | undefined;
let applyingFromRef = false;
const templateVarMark = Decoration.mark({ class: "cm-template-var" });
function buildVarDecorations(view: EditorView): DecorationSet {
  const builder = new RangeSetBuilder<Decoration>();
  for (const range of view.visibleRanges) {
    const text = view.state.doc.sliceString(range.from, range.to);
    for (const match of text.matchAll(/\{\{\s*[A-Za-z_][A-Za-z0-9_]*\s*\}\}/g)) {
      const from = range.from + match.index;
      builder.add(from, from + match[0].length, templateVarMark);
    }
  }
  return builder.finish();
}
const varHighlight = ViewPlugin.fromClass(
  class {
    decorations: DecorationSet;
    constructor(view: EditorView) {
      this.decorations = buildVarDecorations(view);
    }
    update(update: ViewUpdate) {
      if (update.docChanged || update.viewportChanged)
        this.decorations = buildVarDecorations(update.view);
    }
  },
  { decorations: (plugin) => plugin.decorations },
);
const editorTheme = EditorView.theme(
  {
    "&": {
      backgroundColor: "var(--surface-2)",
      color: "var(--ink)",
      fontSize: "var(--text-table)",
      border: "1px solid var(--line)",
      borderRadius: "6px",
    },
    ".cm-scroller": {
      maxHeight: "22rem",
      overflow: "auto",
      fontFamily: "var(--font-mono)",
    },
    ".cm-gutters": { backgroundColor: "var(--surface)", color: "var(--muted)", border: "none" },
    "&.cm-focused": { outline: "none" },
    ".cm-template-var": {
      color: "var(--brand-primary-dark)",
      backgroundColor: "var(--brand-primary-light)",
      borderRadius: "3px",
      fontWeight: "600",
    },
  },
  { dark: true },
);
function createEditor() {
  if (editorView || !editorHost.value || !isTemplate.value) return;
  editorView = new EditorView({
    doc: content.value,
    parent: editorHost.value,
    extensions: [
      basicSetup,
      EditorView.editable.of(canEdit.value),
      EditorState.readOnly.of(!canEdit.value),
      varHighlight,
      editorTheme,
      EditorView.updateListener.of((update) => {
        if (update.docChanged && !applyingFromRef)
          content.value = update.state.doc.toString();
      }),
    ],
  });
}
watch(editorHost, (host) => {
  if (host) createEditor();
  else {
    editorView?.destroy();
    editorView = undefined;
  }
});
watch(content, (text) => {
  if (!editorView) return;
  const current = editorView.state.doc.toString();
  if (current === text) return;
  applyingFromRef = true;
  editorView.dispatch({
    changes: { from: 0, to: editorView.state.doc.length, insert: text },
  });
  applyingFromRef = false;
});
onBeforeUnmount(() => {
  editorView?.destroy();
  editorView = undefined;
});

/* ===================== 通用资源展示分支（其余页面沿用，行为不变） ===================== */

// 详情面板展示服务端原始字段，界面统一用中文标签；未登记的字段保留原键名，避免藏信息。
const LABELS: Record<string, string> = {
  code: "编码",
  name: "名称",
  status: "状态",
  currentVersion: "当前版本",
  updatedAt: "更新时间",
  createdAt: "创建时间",
  publishedAt: "发布时间",
  publishedBy: "发布人",
  description: "说明",
  kind: "类型",
  version: "版本",
  content: "模板内容",
  variables: "变量",
  sha256: "摘要",
  inputSchema: "输入结构",
  outputSchema: "输出结构",
  method: "方法",
  path: "路径",
  baseUrl: "基地址",
  timeoutMs: "超时（毫秒）",
  executionCount: "调用次数",
  successRate: "成功率",
  averageDurationMs: "平均耗时（毫秒）",
};
const labelOf = (key: string) => LABELS[key] ?? key;

const entries = computed(() => {
  if (isTemplate.value) return [];
  const value = props.detail;
  if (!value || typeof value !== "object" || Array.isArray(value)) return [];
  return Object.entries(value)
    .filter(([key, item]) => key !== "content" && key !== "versions")
    .filter(
      ([, item]) =>
        item == null || ["string", "number", "boolean"].includes(typeof item),
    )
    .slice(0, 16);
});
const versions_generic = computed(() =>
  isTemplate.value ? [] : Array.isArray(props.detail?.versions) ? props.detail.versions : [],
);
const nested = computed(
  () =>
    props.detail &&
    typeof props.detail === "object" &&
    Object.values(props.detail).some(
      (item) => item != null && typeof item === "object",
    ),
);
function valueText(value: any, key = "") {
  if (value == null || value === "") return "—";
  if (typeof value === "boolean") return value ? "是" : "否";
  if (key === "status") return statusLabel(String(value));
  if (/(At|Time)$/.test(key)) return displayTime(value);
  const text = String(value);
  return text.length > 300 ? `${text.slice(0, 300)}…` : text;
}
</script>

<template>
  <!-- U10：模板工作台（kind="template"）——编辑/试渲染/版本对比/版本与发布四分区 -->
  <div v-if="detail && isTemplate" class="panel template-workbench">
    <div class="workbench-head">
      <div class="workbench-title">
        <h2>{{ detail.name || detail.code }}</h2>
        <code class="workbench-code">{{ detail.code }}</code>
        <el-tag
          size="small"
          effect="plain"
          :type="selectedVersion?.status === 'PUBLISHED' ? 'success' : 'info'"
          >{{ statusLabel(String(selectedVersion?.status ?? "")) || "未选择版本" }}</el-tag
        >
      </div>
      <p v-if="detail.description" class="muted workbench-desc">{{ detail.description }}</p>
      <p class="workbench-meta">
        <span>版本共 {{ versions.length }} 个</span>
        <span class="meta-divider">·</span>
        <span
          :title="templateRefs.map((ref) => `${ref.appName}（v${ref.version}）`).join('、') || '暂无智能体引用'"
          >被 {{ refAppCount }} 个智能体引用<span
            v-if="referencesUnavailable"
            class="muted"
          >（引用状态暂不可用，可重试刷新）</span
          ></span
        >
        <el-button text size="small" class="ref-refresh" @click="loadReferences">刷新引用</el-button>
      </p>
    </div>
    <ErrorMessage :error="error" />
    <div class="workbench-toolbar">
      <span class="toolbar-label">所选版本</span>
      <el-select
        v-model="selected"
        class="version-select"
        aria-label="选择模板版本"
        size="small"
      >
        <el-option
          v-for="row in versions"
          :key="row.versionNo"
          :value="row.versionNo"
          :label="`v${row.versionNo} · ${statusLabel(row.status)}`"
        />
      </el-select>
      <span v-if="workbenchDirty" class="dirty-hint">有未保存的修改</span>
      <span v-else-if="selectedVersion" class="muted digest-line" :title="selectedVersion.sha256"
        >摘要 <code>{{ shortDigest(selectedVersion) }}</code></span
      >
    </div>
    <el-tabs v-model="activeSection">
      <el-tab-pane label="编辑正文" name="edit">
        <details class="ai-draft" :open="aiOpen">
          <summary @click.prevent="aiOpen = !aiOpen">AI 生成初稿</summary>
          <p class="muted ai-hint">
            描述业务对象与期望输出，生成会把说明发送给已配置的模型。AI 只产草稿：生成后须人工确认修改，保存为新草稿版本并发布后才生效。
          </p>
          <el-input
            v-model="aiDescription"
            type="textarea"
            :rows="3"
            maxlength="3000"
            show-word-limit
            :disabled="aiBusy"
            aria-label="软件或业务说明"
            placeholder="例如，接入设备报修软件，用户要登记故障和查询进度。先收集设备编号、地点和现象，越权时引导联系管理员。"
          />
          <div class="ai-actions">
            <el-checkbox v-model="aiPublic" :disabled="aiBusy">确认这段说明可对外发送</el-checkbox>
            <el-button
              :loading="aiBusy"
              :disabled="!canEdit || !aiPublic || !aiDescription.trim()"
              @click="generateAiDraft"
              >生成并替换正文</el-button
            >
          </div>
          <ErrorMessage :error="aiError" />
        </details>

        <p class="muted edit-hint">
          正文使用双花括号声明变量（如
          <code v-pre>{{topic}}</code>
          ）。修订=保存为新草稿版本（追加不改历史）；已发布版本不受影响。
        </p>
        <div ref="editorHost" class="template-editor" aria-label="模板正文编辑器" />
        <div v-if="draftNote" class="draft-note">
          <label class="toolbar-label" for="template-draft-note">草稿备注（生成来源留痕）</label>
          <el-input
            id="template-draft-note"
            v-model="draftNote"
            type="textarea"
            :rows="2"
            aria-label="草稿备注"
          />
        </div>

        <h3 class="section-title">变量面板</h3>
        <p class="muted">
          正文占位符必须先在面板登记（名称/类型/示例值）才能保存；示例值用于试渲染预填。
        </p>
        <el-alert
          v-if="missingPlaceholders.length"
          type="warning"
          :closable="false"
          class="missing-alert"
        >
          <template #title>
            正文变量 {{ missingPlaceholders.map(formatPlaceholder).join("、") }} 尚未登记，保存会被拦截。
            <el-button text size="small" type="primary" @click="registerMissing"
              >一键登记缺失变量</el-button
            >
          </template>
        </el-alert>
        <div v-if="variables.length" class="variable-table">
          <div v-for="(variable, index) in variables" :key="index" class="variable-row">
            <el-input
              v-model="variable.name"
              aria-label="变量名称"
              placeholder="变量名称"
              :disabled="!canEdit"
            />
            <el-select v-model="variable.type" aria-label="变量类型" :disabled="!canEdit">
              <el-option
                v-for="item in promptVariableTypes"
                :key="item.value"
                :value="item.value"
                :label="item.label"
              />
            </el-select>
            <el-input
              :model-value="defaultValueText(variable.defaultValue)"
              aria-label="示例值"
              placeholder="示例值（试渲染预填）"
              :disabled="!canEdit"
              @update:model-value="applyDefaultValue(variable, $event)"
            />
            <el-checkbox v-model="variable.required" :disabled="!canEdit">必填</el-checkbox>
            <el-button text :disabled="!canEdit" @click="removeVariable(index)">移除</el-button>
          </div>
        </div>
        <p v-else class="muted">正文暂无变量，也尚未手工添加。</p>
        <div class="edit-actions">
          <el-button :disabled="!canEdit || busy" @click="addVariable">添加变量</el-button>
          <el-button
            type="primary"
            :loading="busy"
            :disabled="!canEdit"
            v-permission="'edit'"
            @click="saveDraft"
            >保存为新草稿版本</el-button
          >
          <span v-if="workbenchDirty" class="muted">修订将追加新版本，不改历史版本。</span>
        </div>
      </el-tab-pane>

      <el-tab-pane label="试渲染" name="render">
        <p class="muted">
          把样例值填进所选版本正文，检查智能体实际收到的提示词。示例值已按变量面板填入，可直接修改。
        </p>
        <div v-if="selectedVersion?.variables?.length" class="render-form">
          <div v-for="item in selectedVersion.variables" :key="item.name" class="variable-row">
            <label class="render-label">
              <code>{{ item.name }}</code>
              <span class="muted">{{ promptVariableTypes.find((t) => t.value === item.type)?.label || item.type }}</span>
              <span v-if="item.required" class="required-mark">*</span>
            </label>
            <el-switch
              v-if="item.type === 'boolean'"
              v-model="renderValues[item.name]"
              active-text="是"
              inactive-text="否"
            />
            <el-input-number
              v-else-if="item.type === 'integer'"
              v-model="renderValues[item.name]"
              :precision="0"
              :step="1"
              :aria-label="`变量 ${item.name} 值`"
            />
            <el-input-number
              v-else-if="item.type === 'number'"
              v-model="renderValues[item.name]"
              :aria-label="`变量 ${item.name} 值`"
            />
            <el-input
              v-else-if="item.type === 'string'"
              v-model="renderValues[item.name]"
              type="textarea"
              :rows="2"
              :aria-label="`变量 ${item.name} 值`"
            />
            <el-input
              v-else
              v-model="renderJsonText[item.name]"
              type="textarea"
              :rows="2"
              :aria-label="`变量 ${item.name} 值（JSON）`"
              placeholder="JSON"
            />
          </div>
        </div>
        <p v-else class="muted">所选版本没有声明变量，可直接渲染。</p>
        <div class="render-actions">
          <el-button
            type="primary"
            :loading="busy"
            :disabled="!selected || workbenchDirty || !canEdit"
            v-permission="'edit'"
            @click="renderSelected"
            >试渲染所选版本</el-button
          >
          <span v-if="!selected" class="muted">请先选择版本。</span>
          <span v-else-if="workbenchDirty" class="muted">请先保存正文修改，再试渲染新草稿。</span>
        </div>

        <section v-if="renderResult" aria-label="渲染结果分区预览">
          <h3 class="section-title">装配顺序与分区标注</h3>
          <p class="muted">
            运行时按序装配：平台固定段 → 模板段 → 规则段 → 技能目录段 → 运行时事实段；试渲染只产出模板段。
          </p>
          <div class="assembly-order">
            <span class="segment-chip is-readonly" title="平台固定段：运行时自动装配，不可遮蔽"
              >平台固定段（运行时装配）</span
            >
            <span class="segment-chip is-active">模板段（本次渲染产物 ↓）</span>
            <span class="segment-chip is-readonly">规则段 / 技能目录段 / 运行时事实段（运行时装配）</span>
          </div>
          <div class="render-preview">
            <template v-for="(segment, index) in renderSegments" :key="index">
              <span
                v-if="segment.kind === 'static'"
                class="segment static"
                >{{ segment.text }}</span
              >
              <span
                v-else
                class="segment interp"
                :title="`插值变量 ${formatPlaceholder(String(segment.name))}`"
                >{{ segment.text }}<span class="interp-name">{{ " " + formatPlaceholder(String(segment.name)) }}</span></span
              >
            </template>
          </div>
          <div class="render-raw">
            <div class="render-raw-head">
              <strong>渲染原始结果（服务端返回）</strong>
              <el-button
                text
                size="small"
                @click="copyText(renderResult.text, '渲染结果')"
                >复制结果</el-button
              >
            </div>
            <pre class="template-render-output">{{ renderResult.text }}</pre>
            <p v-if="renderResult.tokenCountEstimate != null" class="muted">
              估算 Token {{ renderResult.tokenCountEstimate }}
            </p>
          </div>
          <details v-if="renderTrail" class="render-trail" open>
            <summary>渲染请求与结果留痕（可复制）</summary>
            <div class="trail-block">
              <div class="render-raw-head">
                <span>请求（{{ renderTrail.requestedAt }}）</span>
                <el-button
                  text
                  size="small"
                  @click="copyText(JSON.stringify(renderTrail.request, null, 2), '请求留痕')"
                  >复制请求</el-button
                >
              </div>
              <pre>{{ JSON.stringify(renderTrail.request, null, 2) }}</pre>
              <div class="render-raw-head">
                <span>响应</span>
                <el-button
                  text
                  size="small"
                  @click="copyText(JSON.stringify(renderTrail.response, null, 2), '响应留痕')"
                  >复制响应</el-button
                >
              </div>
              <pre>{{ JSON.stringify(renderTrail.response, null, 2) }}</pre>
            </div>
          </details>
        </section>
      </el-tab-pane>

      <el-tab-pane label="版本对比" name="diff">
        <p class="muted">任选两版本并排对比：删除行红色、新增行绿色；上方对照两版本摘要。</p>
        <div class="diff-pickers">
          <el-select v-model="diffBase" aria-label="基准版本" class="version-select">
            <el-option
              v-for="row in versions"
              :key="row.versionNo"
              :value="row.versionNo"
              :label="versionLabel(row.versionNo)"
            />
          </el-select>
          <span class="muted">对比</span>
          <el-select v-model="diffTarget" aria-label="对比版本" class="version-select">
            <el-option
              v-for="row in versions"
              :key="row.versionNo"
              :value="row.versionNo"
              :label="versionLabel(row.versionNo)"
            />
          </el-select>
        </div>
        <div v-if="diffBase && diffTarget" class="digest-compare">
          <div class="digest-cell">
            <span class="muted">基准 {{ versionLabel(diffBase) }}</span>
            <code :title="versions.find((row) => row.versionNo === diffBase)?.sha256">{{
              shortDigest(versions.find((row) => row.versionNo === diffBase))
            }}</code>
          </div>
          <div class="digest-cell">
            <span class="muted">对比 {{ versionLabel(diffTarget) }}</span>
            <code :title="versions.find((row) => row.versionNo === diffTarget)?.sha256">{{
              shortDigest(versions.find((row) => row.versionNo === diffTarget))
            }}</code>
          </div>
        </div>
        <p v-if="versions.length < 2" class="muted">只有 {{ versions.length }} 个版本，保存新草稿版本后即可对比。</p>
        <template v-else>
          <p class="muted">差异行数：{{ diffChangedCount }}</p>
          <div class="diff-grid" role="table" aria-label="版本差异对比">
            <template v-for="(row, index) in diffRows" :key="index">
              <pre
                class="diff-cell"
                :class="row.left ? row.left.kind : 'empty'"
              ><span v-if="row.left" class="diff-no">{{ row.left.no }}</span>{{ row.left?.text ?? " " }}</pre>
              <pre
                class="diff-cell"
                :class="row.right ? row.right.kind : 'empty'"
              ><span v-if="row.right" class="diff-no">{{ row.right.no }}</span>{{ row.right?.text ?? " " }}</pre>
            </template>
          </div>
        </template>
      </el-tab-pane>

      <el-tab-pane label="版本与发布" name="release">
        <p class="muted">
          仅草稿可发布；发布后版本只读、徽标变绿。智能体引用「模板+精确版本」，引用该版本的应用数由应用配置扫描（只读展示）。
        </p>
        <el-table :data="versions" size="small" stripe>
          <el-table-column label="版本" width="80">
            <template #default="{ row }">
              <el-button
                text
                size="small"
                :type="row.versionNo === selected ? 'primary' : ''"
                @click="selected = row.versionNo"
                >v{{ row.versionNo }}</el-button
              >
            </template>
          </el-table-column>
          <el-table-column label="状态" width="100">
            <template #default="{ row }">
              <el-tag
                size="small"
                effect="plain"
                :type="row.status === 'PUBLISHED' ? 'success' : row.status === 'DRAFT' ? 'info' : 'warning'"
                >{{ statusLabel(row.status) }}</el-tag
              >
            </template>
          </el-table-column>
          <el-table-column label="摘要" min-width="150">
            <template #default="{ row }">
              <code class="digest-line" :title="row.sha256">{{ shortDigest(row) }}</code>
            </template>
          </el-table-column>
          <el-table-column label="引用" min-width="130">
            <template #default="{ row }">
              <span
                v-if="row.status === 'PUBLISHED'"
                class="muted"
                :title="refTitlesFor(row.versionNo) || '暂无智能体引用'"
                >被 {{ refCountFor(row.versionNo) }} 个智能体引用</span
              >
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="130">
            <template #default="{ row }">
              <el-button
                v-if="row.status === 'DRAFT'"
                type="primary"
                size="small"
                :loading="busy"
                :disabled="!canEdit"
                v-permission="'edit'"
                @click="publishVersion(row)"
                >发布此版本</el-button
              >
              <span v-else class="muted">只读</span>
            </template>
          </el-table-column>
        </el-table>
        <p v-if="selectedVersion?.status === 'PUBLISHED'" class="muted">
          所选 v{{ selected }} 已发布：智能体编排引用「模板+该精确版本」；修改正文请回到「编辑正文」保存为新草稿版本。
        </p>
      </el-tab-pane>
    </el-tabs>
    <details v-if="versions.length" class="raw-response">
      <summary>原始响应（版本记录）</summary>
      <pre>{{ JSON.stringify(versions, null, 2) }}</pre>
    </details>
  </div>

  <!-- 通用只读展示分支（Skills/Apps/Providers/Entries/ModelManagement/Audit/Evaluations 沿用） -->
  <div v-else-if="detail" class="panel">
    <h2>详情</h2>
    <p class="muted">
      展示服务端返回的可读字段；完整原始响应保留在下方折叠区，便于核对事实。
    </p>
    <el-descriptions v-if="entries.length" :column="2" border>
      <el-descriptions-item
        v-for="[key, value] in entries"
        :key="key"
        :label="labelOf(key)"
        >{{ valueText(value, key) }}</el-descriptions-item
      >
    </el-descriptions>
    <EmptyState v-else variant="filtered" description="服务端返回中没有可展示的字段；完整原始响应见下方折叠区。" action-text="" />

    <template v-if="detail.content">
      <h3>模板内容</h3>
      <pre class="template-content">{{ detail.content }}</pre>
    </template>

    <template v-if="versions_generic.length">
      <h3>版本记录</h3>
      <el-table :data="versions_generic" size="small" stripe>
        <el-table-column prop="version" label="版本" width="80" />
        <el-table-column label="状态" width="100">
          <template #default="{ row }">{{ statusLabel(row.status) }}</template>
        </el-table-column>
        <el-table-column prop="content" label="内容" show-overflow-tooltip />
        <el-table-column prop="publishedAt" label="发布时间" width="180" />
      </el-table>
    </template>

    <details v-if="nested">
      <summary>原始响应</summary>
      <pre>{{ JSON.stringify(detail, null, 2) }}</pre>
    </details>
  </div>
</template>

<style scoped>
h3 {
  margin: 1.25rem 0 0.5rem;
  font-size: var(--text-body);
  font-weight: 600;
}
.template-content {
  margin: 0;
  padding: 12px 14px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface-2);
  color: var(--text);
  font-family: inherit;
  font-size: var(--text-table);
  line-height: 1.8;
  white-space: pre-wrap;
  word-break: break-word;
}

/* —— U10 模板工作台 —— */
.template-workbench {
  display: flex;
  flex-direction: column;
  gap: var(--sp-2);
}
.workbench-head h2 {
  margin: 0;
}
.workbench-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-2);
}
.workbench-code {
  color: var(--muted);
  font-size: var(--text-meta);
}
.workbench-desc {
  margin: var(--sp-1) 0 0;
  overflow-wrap: anywhere;
}
.workbench-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-2);
  margin: var(--sp-1) 0 0;
  font-size: var(--text-meta);
}
.meta-divider {
  color: var(--muted);
}
.ref-refresh {
  margin-left: 0;
}
.workbench-toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-2);
}
.toolbar-label {
  font-size: var(--text-meta);
  color: var(--muted);
}
.version-select {
  width: 12rem;
}
.dirty-hint {
  color: var(--st-suspend-text);
  font-size: var(--text-meta);
}
.digest-line {
  font-family: var(--font-mono);
  font-size: var(--text-meta);
}
.ai-draft {
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: var(--sp-2) var(--sp-3);
  margin-bottom: var(--sp-3);
}
.ai-draft summary {
  cursor: pointer;
  font-weight: 600;
}
.ai-hint,
.edit-hint {
  margin: var(--sp-2) 0;
}
.ai-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-3);
  margin-top: var(--sp-2);
}
.ai-actions .el-button + .el-button {
  margin-inline-start: 0;
}
.template-editor {
  margin-top: var(--sp-2);
}
.draft-note {
  margin-top: var(--sp-3);
  display: flex;
  flex-direction: column;
  gap: var(--sp-1);
}
.section-title {
  margin-top: var(--sp-4);
}
.missing-alert {
  margin: var(--sp-2) 0;
}
.variable-table,
.render-form {
  display: flex;
  flex-direction: column;
  gap: var(--sp-2);
  margin-top: var(--sp-2);
}
.variable-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--sp-2);
}
.variable-row .el-input,
.variable-row .el-select {
  flex: 1 1 8rem;
}
.render-label {
  display: flex;
  align-items: center;
  gap: var(--sp-1);
  min-width: 9rem;
  font-size: var(--text-meta);
}
.render-label code {
  font-family: var(--font-mono);
  color: var(--brand-primary-dark);
}
.required-mark {
  color: var(--st-fail);
}
.edit-actions,
.render-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-2);
  margin-top: var(--sp-3);
}
.edit-actions .el-button + .el-button,
.render-actions .el-button + .el-button {
  margin-inline-start: 0;
}
.assembly-order {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-2);
  margin: var(--sp-2) 0;
}
.segment-chip {
  padding: 0.15rem 0.6rem;
  border-radius: 999px;
  font-size: var(--text-meta);
  border: 1px solid var(--line);
}
.segment-chip.is-readonly {
  color: var(--muted);
  background: var(--surface-2);
}
.segment-chip.is-active {
  color: var(--brand-primary-dark);
  border-color: var(--brand-primary);
  background: var(--brand-primary-light);
}
.render-preview {
  padding: var(--sp-3);
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface-2);
  font-size: var(--text-table);
  line-height: 1.8;
  white-space: pre-wrap;
  word-break: break-word;
}
.segment.static {
  color: var(--ink);
}
.segment.interp {
  background: color-mix(in srgb, var(--st-ok) 16%, transparent);
  color: var(--st-ok-text);
  border-radius: 3px;
  padding: 0 0.2rem;
}
.interp-name {
  color: var(--muted);
  font-family: var(--font-mono);
  font-size: var(--text-meta);
}
.render-raw {
  margin-top: var(--sp-3);
}
.render-raw-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--sp-2);
  margin: var(--sp-2) 0 var(--sp-1);
}
.render-raw-head .el-button {
  margin-left: 0;
}
.template-render-output,
.trail-block pre,
.raw-response pre,
.render-trail pre {
  margin: 0;
  padding: var(--sp-2) var(--sp-3);
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface-2);
  font-size: var(--text-meta);
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}
.render-trail,
.raw-response {
  margin-top: var(--sp-3);
}
.render-trail summary,
.raw-response summary {
  cursor: pointer;
}
.trail-block {
  display: flex;
  flex-direction: column;
  gap: var(--sp-1);
}
.diff-pickers {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-2);
  margin: var(--sp-2) 0;
}
.digest-compare {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(16rem, 1fr));
  gap: var(--sp-2);
  margin-bottom: var(--sp-2);
}
.digest-cell {
  display: flex;
  align-items: center;
  gap: var(--sp-2);
  font-size: var(--text-meta);
}
.digest-cell code {
  font-family: var(--font-mono);
}
.diff-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 2px;
  border: 1px solid var(--line);
  border-radius: 6px;
  overflow: hidden;
  max-height: 28rem;
  overflow-y: auto;
}
.diff-cell {
  margin: 0;
  padding: 0 0.4rem;
  font-family: var(--font-mono);
  font-size: var(--text-meta);
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-word;
  background: var(--surface);
}
.diff-cell.same {
  color: var(--ink);
}
.diff-cell.del {
  background: color-mix(in srgb, var(--st-fail) 16%, transparent);
  color: var(--st-fail-text);
}
.diff-cell.add {
  background: color-mix(in srgb, var(--st-ok) 14%, transparent);
  color: var(--st-ok-text);
}
.diff-cell.empty {
  background: var(--surface-2);
}
.diff-no {
  display: inline-block;
  min-width: 2.2rem;
  margin-right: 0.4rem;
  color: var(--muted);
  text-align: right;
  user-select: none;
}
@media (max-width: 900px) {
  .diff-grid {
    grid-template-columns: 1fr;
  }
}
</style>
