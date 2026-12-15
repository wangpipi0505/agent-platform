<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from "vue";
import { useRoute, onBeforeRouteUpdate } from "vue-router";
import ChatConfig from "../ChatConfig.vue";
import PageError from "../PageError.vue";
import PageHeader from "../PageHeader.vue";
// F2-1：records/:runId 跳出为独立路由（app-run-record，见 router.ts），
// 工作区内嵌 RunDetail 分支随之移除；智能体头复用 resource-format 的状态文案。
import { displayTime, statusLabel } from "./resources/resource-format";
import { usePageOperation, usePageTitle } from "../usePageOperation";
import { useUnsavedChanges } from "../../../shared/useUnsavedChanges";
import { confirmDanger } from "../../../shared/components/DangerConfirm";
import { buildEnvironmentConfirmation, isGateRejection, type EnvironmentConfirmation, type GateRejection } from "../publish-gate";
import AppOverviewPanel from "./workspace/AppOverviewPanel.vue";
// F3-5：概览 manifest 分区卡编辑（七分区受控编辑/CAS 保存/预检同屏），校验状态联动智能体头。
import ManifestPanel from "./workspace/ManifestPanel.vue";
import DraftConflictPanel from "./workspace/DraftConflictPanel.vue";
import DraftHistoryDrawer from "./workspace/DraftHistoryDrawer.vue";
import { copyDraft, type DraftConflict, type DraftObject } from "./workspace/draft-conflict";
import AppPublishPanel from "./workspace/AppPublishPanel.vue";
import AppRunPanel from "./workspace/AppRunPanel.vue";
import AppChatPanel from "./workspace/AppChatPanel.vue";
import PortalConversation from "../../../shared/PortalConversation.vue";
import AppRunsPanel from "./workspace/AppRunsPanel.vue";
import {
  emptyAppDetail,
  parseAppDetail,
  writableAppConfig,
  type AppDetail,
  type EvaluationSnapshot,
  type PublishedPointer,
} from "../../../shared/resource-types";
import type { PublishPrecheck } from "../publish-gate";


const FlowDesigner = defineAsyncComponent(
  () => import("../../../flow-designer/FlowDesigner.vue"),
);
const DebugPanel = defineAsyncComponent(
  () => import("../../../debug-panel/DebugPanel.vue"),
);

const route = useRoute();
const { auth, api, busy, error, trace, success, failure, operation } =
  usePageOperation();
const code = computed(() => String(route.params.code || ""));
const tab = computed(() => {
  const parts = route.params.tabMatch;
  return (Array.isArray(parts) ? parts.join("/") : String(parts || "")) || "overview";
});

// MNT-03：应用详情/预检/评测/发布回执稳定外壳（预检复用 publish-gate 的 PublishPrecheck）。
const app = ref<AppDetail>(emptyAppDetail());
usePageTitle(() => app.value?.name || code.value || "智能体工作区");
const flow = ref<any>();
const mockWorkspace = import.meta.env.VITE_MOCK === 'true';
const livePublishedChat = computed(() =>
  !mockWorkspace && app.value.type === 'CHAT' && !['DISABLED','ARCHIVED'].includes(app.value.status) && Number(app.value.currentVersionNo) > 0);
const supportsChat = computed(() => app.value.type !== 'FLOW' || code.value === 'user-governance-assistant' || flow.value?.definition?.trigger === 'CHAT');
const catalogs = ref({
  models: [] as any[],
  skills: [] as any[],
  templates: [] as any[],
});
const versions = ref<any[]>([]);
type DraftSection = "metadata" | "config" | "flow";
const chatEditor = ref<InstanceType<typeof ChatConfig>>();
const flowEditor = ref<InstanceType<typeof FlowDesigner>>();
const configDirty = ref(false), flowDirty = ref(false);
const savedApp = shallowRef<any>(null);
const activeConflict = shallowRef<(DraftConflict & {section:DraftSection; detail:any}) | null>(null);
const mergedSensitive = ref(false);
const savedAt = ref("");
function metadataFields(value: AppDetail) {
  return {name:value.name,description:value.description,domain:value.domain,bizCategory:value.bizCategory,tags:value.tags ?? []};
}
const metadataDirty = computed(() => !!savedApp.value && JSON.stringify(metadataFields(app.value)) !== JSON.stringify(metadataFields(savedApp.value)));
// F3-5：manifest 分区卡校验状态（ManifestPanel 上抛）——智能体头 [提交发布] checklist 联动口径：
// 仅当服务端存在 manifest 头修订（exists）且当前草稿校验不过时禁用提交；
// 无 manifest 的应用预检整组 SKIPPED（存量发布口径），联动不生效。
const manifestPanelRef = ref<InstanceType<typeof ManifestPanel> | null>(null);
const manifestState = ref({
  loaded: false,
  exists: false,
  ok: true,
  issues: [] as { path: string; code: string; message: string }[],
  revision: null as number | null,
  dirty: false,
});
const manifestBlocked = computed(
  () => manifestState.value.loaded && manifestState.value.exists && !manifestState.value.ok,
);
const manifestBlockHint = computed(() =>
  manifestBlocked.value
    ? `manifest 校验未通过（${manifestState.value.issues.length} 项）：` +
      `${manifestState.value.issues[0]?.path ?? ""} ${manifestState.value.issues[0]?.message ?? ""}` +
      "——请在概览 manifest 分区卡修复 issues 后保存，再提交发布"
    : "",
);
function onManifestState(next: typeof manifestState.value) {
  manifestState.value = next;
}
function invalidateCandidate() {
  precheckStale.value = true;
  precheck.value = null;
  gateBlocked.value = null;
  evaluation.value = null;
  environmentConfirmation.value = null;
  published.value = null;
  requestNo.value = "";
}
function onManifestSaved(_result: unknown, sensitive: boolean) {
  invalidateCandidate();
  if (sensitive) void nextTick().then(check);
}
const dirty = computed(() => metadataDirty.value || configDirty.value || manifestState.value.dirty || flowDirty.value || mergedSensitive.value || !!activeConflict.value);
const leaveDialog = ref(false);
const trialOpen = ref(false), trialChoice = ref(false);
async function openTrial(save: boolean) {
  if (save && !await saveAll()) return;
  trialChoice.value = false;
  trialOpen.value = true;
}
let pendingDecision: ((choice:"save" | "discard" | "cancel") => void) | undefined;
function finishLeave(choice:"save" | "discard" | "cancel") {
  pendingDecision?.(choice);
  pendingDecision = undefined;
  leaveDialog.value = false;
}
function resetWorkspaceDraft() {
  finishLeave("cancel");
  activeConflict.value = null;
  mergedSensitive.value = false;
  if (savedApp.value) {
    app.value = copyDraft(savedApp.value);
    chatEditor.value?.applyConfig(savedApp.value.config);
    if (flow.value) flowEditor.value?.applyDraft(flow.value);
  }
  configDirty.value = false;
  flowDirty.value = false;
  manifestPanelRef.value?.resetDraft();
}
const {guard: guardEdits} = useUnsavedChanges({
  isDirty: () => dirty.value,
  securityKey: () => auth.token ?? undefined,
  decide: () => {
    if (pendingDecision || busy.value || manifestPanelRef.value?.saving) return Promise.resolve("cancel");
    leaveDialog.value = true;
    return new Promise(resolve => { pendingDecision = resolve; });
  },
  save: saveAll,
  onReset: resetWorkspaceDraft,
});
onBeforeRouteUpdate(guardEdits);
function beforeUnload(event: BeforeUnloadEvent) {
  if (dirty.value) { event.preventDefault(); event.returnValue = ""; }
}
onMounted(() => window.addEventListener("beforeunload",beforeUnload));
onBeforeUnmount(() => { finishLeave("cancel"); window.removeEventListener("beforeunload",beforeUnload); });
async function guardedReload() { if (await guardEdits()) await load(); }
const refreshKey = ref(0);
const precheck = ref<PublishPrecheck | null>(null);
const precheckStale = ref(false);
const gateBlocked = ref<GateRejection | null>(null);
const published = ref<PublishedPointer | null>(null);
const evaluation = ref<EvaluationSnapshot | null>(null);
const evaluationNeedsCheck = ref(false);
const evaluationWorking = ref(false);
const requestNo = ref("");
type PendingPublication = { requestNo: string; candidateSha256: string; draftRev: number };
const pendingRelease = ref<PendingPublication | null>(null);
const releaseNotice = ref("");
const checkedMissing = ref(false);
const awaitingReceipt = computed(() => !!pendingRelease.value && !checkedMissing.value);
const releaseKey = computed(() => JSON.stringify(["app-publish", auth.user?.tenantId, auth.user?.principalId, code.value]));
const volatileReleases = new Map<string, PendingPublication>();
function rememberRelease(value: PendingPublication | null) {
  pendingRelease.value = value;
  checkedMissing.value = false;
  // Only a correlation key survives a refresh in this tab. Every result comes from the service.
  const key = releaseKey.value;
  try {
    if (value) sessionStorage.setItem(key, JSON.stringify(value));
    else sessionStorage.removeItem(key);
    volatileReleases.delete(key);
  } catch {
    if (value) volatileReleases.set(key, value);
    else volatileReleases.delete(key);
  }
}
function restorePendingRelease() {
  pendingRelease.value = volatileReleases.get(releaseKey.value) ?? null;
  try {
    const saved = sessionStorage.getItem(releaseKey.value);
    if (!saved) return;
    const entry = JSON.parse(saved);
    if (typeof entry?.requestNo === "string" && Number.isInteger(entry.draftRev) && typeof entry.candidateSha256 === "string")
      pendingRelease.value = entry;
  } catch { /* The workspace can still be viewed when the tab disallows storage. */ }
}
function applyReleaseDetail(detail: AppDetail) {
  if (dirty.value) {
    // A readback may arrive after the editor changed. Keep the local draft and its CAS baseline.
    app.value.currentVersionNo = detail.currentVersionNo;
    app.value.status = detail.status;
    return;
  }
  app.value = detail;
  savedApp.value = copyDraft(detail);
}
async function readRelease() {
  const pending = pendingRelease.value;
  if (!pending) return;
  const appCode = code.value, key = releaseKey.value;
  const applicable = () => releaseKey.value === key && pendingRelease.value?.requestNo === pending.requestNo;
  const path = `/admin/apps/${encodeURIComponent(appCode)}`;
  try {
    const result = await api(path + "/publish/operation?requestNo=" + encodeURIComponent(pending.requestNo));
    if (!applicable()) return;
    if (result?.status !== "COMMITTED" || result.appCode !== appCode || result.requestNo !== pending.requestNo ||
        result.candidateSha256 !== pending.candidateSha256 || result.draftRev !== pending.draftRev || !result.versionNo)
      throw Error("回读凭据与原候选不符，请按操作号核查发布记录。");
    const [detail, history] = await Promise.all([api<AppDetail>(path), api<any[]>(path + "/versions")]);
    if (!applicable()) return;
    if (!history.some(row => row.versionNo === result.versionNo && row.candidateSha256 === pending.candidateSha256 && row.draftRev === pending.draftRev))
      throw Error("已读取提交记录，版本历史尚待核对。");
    applyReleaseDetail(detail);
    versions.value = history;
    releaseNotice.value = `操作 ${pending.requestNo} 已提交 v${result.versionNo}。当前版本 v${detail.currentVersionNo}（${statusLabel(detail.status)}），宿主接入需另行验证。`;
    precheckStale.value = true;
    rememberRelease(null);
  } catch (problem: any) {
    if (!applicable()) return;
    checkedMissing.value = problem?.code === "PUBLISH_OPERATION_UNCONFIRMED";
    if (checkedMissing.value) precheckStale.value = true;
    releaseNotice.value = checkedMissing.value ? "尚未查到已提交记录。可稍后继续核对，或重新预检后明确确认重试。" : "发布结果待核对，请按原操作号再次查询。";
    if (!checkedMissing.value && problem?.code !== "ERR_NETWORK") throw problem;
  }
}
const environmentConfirmation = ref<EnvironmentConfirmation | null>(null);
const environmentConfirmed = computed(() => {
  if (!precheck.value || !environmentConfirmation.value) return false;
  try { return !!buildEnvironmentConfirmation(precheck.value, environmentConfirmation.value); }
  catch { return false; }
});

function confirmEnvironment(confirmed: boolean) {
  environmentConfirmation.value = null;
  if (!confirmed || busy.value || precheckStale.value || evaluationWorking.value || evaluationNeedsCheck.value) return;
  const current = precheck.value;
  try {
    if (!current) throw new Error("请先完成当前候选的发布预检");
    const selected = {
      precheckId: current.precheckId,
      evalReportId: current.evalReportId ?? "",
      evidenceSha256: current.environmentEvidenceSha256 ?? "",
    };
    if (!buildEnvironmentConfirmation(current, selected)) throw new Error("本次预检无需演示发布确认");
    environmentConfirmation.value = selected;
  } catch (problem) { failure(problem); }
}

// 确认只属于这次预检与当前身份；重新预检、改稿、评测或身份切换均不能继承旧勾选。
watch([() => precheck.value, () => precheck.value?.precheckId, () => precheck.value?.evalReportId,
  () => precheck.value?.environmentEvidenceSha256, () => precheck.value?.publicationTarget,
  () => precheck.value?.evaluationEnvironment, () => precheck.value?.environmentConfirmationRequired,
  () => precheckStale.value, () => evaluationWorking.value, () => evaluationNeedsCheck.value,
  () => gateBlocked.value, () => auth.generation, () => auth.token,
  () => auth.user?.tenantId, () => auth.user?.principalId, () => auth.roles.join(",")],
  () => { environmentConfirmation.value = null; }, { flush: "sync" });
watch(error, (message) => { if (message) environmentConfirmation.value = null; }, { flush: "sync" });

async function load() {
  if (!code.value || !auth.token) return;
  await operation(async () => {
    detailReset();
    app.value = emptyAppDetail();
    refreshKey.value = 0;
    const requested = route.fullPath;
    const next = await api<any>(
      `/admin/apps/${encodeURIComponent(code.value)}`,
    );
    if (route.fullPath !== requested) return;
    app.value = next;
    savedApp.value = copyDraft(next);
    savedAt.value = next.updatedAt ?? "";
    refreshKey.value++;
    if (tab.value === "orchestration/flow") {
      const detail = await api<any>(
        `/admin/flows/${encodeURIComponent(code.value)}`,
      );
      if (route.fullPath !== requested) return;
      flow.value = detail;
      app.value = detail;
      savedApp.value = copyDraft(detail);
      const results = await Promise.allSettled(
        ["/admin/model-entries", "/admin/skills", "/admin/prompt-templates"].map(
          (path) => api<any[]>(path),
        ),
      );
      results.forEach((result, index) => {
        const key = (["models", "skills", "templates"] as const)[index];
        catalogs.value[key] =
          result.status === "fulfilled" ? result.value : [];
        if (result.status === "rejected") failure(result.reason);
      });
    }
    if (["overview", "run", "orchestration/publish"].includes(tab.value) || (tab.value === "chat" && !mockWorkspace && next.type === "FLOW" && next.currentVersionNo))
      versions.value = await api(
        `/admin/apps/${encodeURIComponent(code.value)}/versions`,
      );
  });
}
function detailReset() {
  history.value = null;
  trialOpen.value = trialChoice.value = false;
  restorePendingRelease();
  checkedMissing.value = false;
  releaseNotice.value = "";
  savedApp.value = null;
  activeConflict.value = null;
  mergedSensitive.value = false;
  configDirty.value = flowDirty.value = false;
  environmentConfirmation.value = null;
  precheck.value = null;
  precheckStale.value = false;
  gateBlocked.value = null;
  configSaveError.value = null; // D4：换应用/刷新后旧保存冲突不再残留
  manifestState.value = {
    loaded: false,
    exists: false,
    ok: true,
    issues: [],
    revision: null,
    dirty: false,
  };
  published.value = null;
  evaluation.value = null;
  evaluationNeedsCheck.value = false;
  evaluationWorking.value = false;
  flow.value = undefined;
  versions.value = [];
  requestNo.value = "";
}

function evaluationActivity(active: boolean) {
  evaluationWorking.value = active;
  if (active) evaluationNeedsCheck.value = true;
}

// D4（U16-04）：对话配置保存的服务端契约错误（400/409/422 且带 code）不再走全局 toast——
// 收进 ChatConfig 的错误折叠（主文案=中文处置建议且不含 traceId，错误码/追踪编号/原始报文
// 进"详情"折叠）；网络/会话类错误（401/403/超时等）维持既有 toast 链路。load 时随 detailReset 清空。
const configSaveError = ref<{ message: string; code?: string; traceId?: string; raw?: string } | null>(null);
function sectionFields(detail: any, section: DraftSection): DraftObject {
  if (section === "metadata") return metadataFields(detail);
  if (section === "flow") return {definition:detail.definition,layout:detail.layout ?? {}};
  return writableAppConfig(chatEditor.value?.normalized(detail.config) ?? detail.config ?? {});
}
async function saveSection(section: DraftSection, local: DraftObject) {
  if (busy.value || activeConflict.value || !auth.can("edit")) return false;
  const base = savedApp.value, path = route.fullPath, session = auth.snapshot();
  if (!base) return false;
  const selected = () => session.current() && path === route.fullPath;
  const appPath = "/admin/apps/" + encodeURIComponent(code.value);
  const url = section === "flow" ? "/admin/flows/" + encodeURIComponent(code.value) : appPath + (section === "config" ? "/config" : "");
  const draft = section === "config" ? writableAppConfig(local) : local;
  const body = {draftRev:base.draftRev, ...(section === "config" ? {config:draft} : draft),
    ...(section === "flow" ? {expectedLayout:base.layout ?? {}} : {})};
  let saved = false;
  const requiresCheck = mergedSensitive.value;
  configSaveError.value = null;
  await operation(async () => {
    try {
      const result = await api<any>(url, "PUT", body);
      if (!selected()) return;
      savedApp.value = copyDraft(result);
      app.value = result;
      if (section === "flow") flow.value = result;
      savedAt.value = result.updatedAt ?? "";
      mergedSensitive.value = false;
      invalidateCandidate();
      success("草稿已保存");
      saved = true;
    } catch (e:any) {
      if (!selected()) return;
      if (e?.status === 409 && e.code === "DRAFT_CONFLICT") {
        invalidateCandidate();
        const detail = await api<any>(appPath);
        if (selected()) activeConflict.value = {section,base:sectionFields(base,section),local:copyDraft(draft),
          remote:sectionFields(detail,section),revision:detail.draftRev,detail};
      } else if (section === "config" && [400,409,422].includes(e?.status) && e?.code) {
        configSaveError.value = {message:String(e.userMessage || e.message || "配置保存失败"),code:e.code,traceId:e.traceId};
      } else throw e;
    }
  });
  if (saved && requiresCheck && selected()) { await nextTick(); await check(); }
  return saved;
}
async function applyConflict(value: DraftObject, sensitive:boolean) {
  const conflict = activeConflict.value;
  if (!conflict) return;
  savedApp.value = copyDraft(conflict.detail);
  app.value = copyDraft(conflict.detail);
  if (conflict.section === "flow") flow.value = conflict.detail;
  if (conflict.section === "metadata") Object.assign(app.value,value);
  await nextTick();
  if (conflict.section === "config") chatEditor.value?.applyConfig(value);
  if (conflict.section === "flow") flowEditor.value?.applyDraft(value);
  mergedSensitive.value ||= sensitive;
  activeConflict.value = null;
}
const history = shallowRef<{draft:DraftObject;baseline:DraftObject;section:DraftSection} | null>(null);
function openHistory() {
  if (!savedApp.value || activeConflict.value) return;
  const section = tab.value === "overview" ? "metadata" : tab.value === "orchestration/chat" ? "config" : "flow";
  const draft = section === "metadata" ? metadataFields(app.value) : section === "config" ? chatEditor.value?.currentDraft() : flowEditor.value?.currentDraft();
  if (draft) history.value = {section,draft:copyDraft(draft),baseline:sectionFields(savedApp.value,section)};
}
function historyFields(snapshot:DraftObject) {
  const section = history.value!.section;
  if (section === "config" && !snapshot.config || section === "flow" && !snapshot.definition ||
      section === "metadata" && !Object.hasOwn(snapshot,"name")) throw new Error("此历史快照缺少该分区的数据");
  const fields = sectionFields(snapshot,section);
  // Published definitions omit the editor-only layout. Keep the current positions on restore.
  if (section === "flow") fields.layout = history.value!.draft.layout;
  return fields;
}
function restoreFields(value:DraftObject,sensitive:boolean) {
  const section = history.value?.section;
  if (section === "metadata") Object.assign(app.value,value);
  if (section === "config") chatEditor.value?.applyConfig(value);
  if (section === "flow") flowEditor.value?.applyDraft(value);
  mergedSensitive.value ||= sensitive;
  history.value = null;
  invalidateCandidate();
}
const saveConfig = (value: DraftObject) => saveSection("config",value);
const saveFlow = (value: DraftObject) => saveSection("flow",value);
const saveMetadata = () => saveSection("metadata",metadataFields(app.value));
async function saveAll() {
  if (busy.value || activeConflict.value || !auth.can("edit")) return false;
  if (tab.value === "orchestration/chat") {
    const value = chatEditor.value?.currentDraft();
    return !!value && await saveConfig(value);
  }
  if (tab.value === "orchestration/flow") {
    const value = flowEditor.value?.currentDraft();
    return !!value && await saveFlow(value);
  }
  if (metadataDirty.value && !await saveMetadata()) return false;
  if (manifestState.value.dirty && !await manifestPanelRef.value?.save()) return false;
  return !dirty.value;
}
async function check() {
  if (busy.value) return;
  if (dirty.value) { failure(new Error("请先保存正在编辑的草稿，再预检当前候选。")); return; }
  environmentConfirmation.value = null;
  const requestedPath = route.fullPath;
  const requestedCode = code.value;
  const requestedRev = app.value?.draftRev;
  await operation(async () => {
    let result;
    try {
      result = await api(
        `/admin/apps/${requestedCode}/publish/precheck`,
        "POST",
      );
    } catch (e) {
      if (isGateRejection(e)) {
        // 门禁 409 是发布面板"为何被拦"的同屏素材：在此消费，不再弹全局错误条。
        // 后端在抛 409 前已落完整检查快照，但响应体只带 code/message/traceId。
        if (
          route.fullPath === requestedPath &&
          code.value === requestedCode &&
          app.value?.draftRev === requestedRev
        )
          gateBlocked.value = {
            status: e.status,
            code: e.code,
            message: e.message,
            traceId: e.traceId,
          };
        return;
      }
      throw e;
    }
    if (
      route.fullPath !== requestedPath ||
      code.value !== requestedCode ||
      app.value?.draftRev !== requestedRev
    )
      return;
    if (
      evaluation.value &&
      (evaluation.value.candidateSha256 !== result.candidateSha256 ||
        evaluation.value.draftRev !== result.draftRev)
    )
      evaluation.value = null;
    precheck.value = result;
    gateBlocked.value = null;
    evaluationNeedsCheck.value = false;
    precheckStale.value = false;
    const pending = pendingRelease.value;
    requestNo.value = pending && pending.candidateSha256 === result.candidateSha256 && pending.draftRev === result.draftRev
      ? pending.requestNo : crypto.randomUUID();
  });
}
function onEvaluationReport(value: any) {
  if (
    value.appCode !== code.value ||
    value.draftRev !== precheck.value?.draftRev ||
    value.candidateSha256 !== precheck.value?.candidateSha256
  )
    return;
  evaluation.value = value;
  evaluationNeedsCheck.value = true;
}
const canAuthorizeRelease = computed(() =>
  auth.user?.capabilities?.includes("release.authorize")
    ?? (import.meta.env.VITE_AUTH_MODE === "dev" && auth.roles.includes("ADMIN")),
);

async function commit() {
  if (!canAuthorizeRelease.value || busy.value) return;
  if (pendingRelease.value && !checkedMissing.value) { await operation(readRelease); return; }
  if (dirty.value) { failure(new Error("请先保存并重新预检当前草稿。")); return; }
  if (!precheck.value?.passed || precheckStale.value) { failure(new Error("请先在评测与版本发布页完成当前草稿预检。")); return; }
  const selectedPath = route.fullPath, selectedCode = code.value, selected = precheck.value;
  const stillSelected = () => route.fullPath === selectedPath && code.value === selectedCode && precheck.value === selected && !precheckStale.value;
  if (import.meta.env.VITE_MOCK !== "true" && app.value.currentVersionNo) {
    try {
      const list = await api<any[]>(`/admin/config-releases?appCode=${encodeURIComponent(code.value)}`);
      const target = versions.value.find(row => row.candidateSha256 === precheck.value?.candidateSha256 && row.draftRev === precheck.value?.draftRev);
      const conflict = list.filter(row => row.status === "ACTIVE" && (!target || row.appVersion !== target.versionNo || row.candidateSha256 !== target.candidateSha256));
      if (conflict.length) throw Error("请在维护窗口停用不匹配的环境配置：" + conflict.map(row => row.activationScope).join("、"));
    } catch (e) { failure(e); return; }
  }
  if (!stillSelected()) return;
  const demo = precheck.value?.publicationTarget === "NON_PRODUCTION" && precheck.value?.evaluationEnvironment === "DEMO";
  // F1-3：原生 confirm 清零，候选发布改走 DangerConfirm（文案按目标环境区分）。
  if (
    !(await confirmDanger({
      title: pendingRelease.value?.requestNo === requestNo.value ? "使用原操作号重试发布" : "发布候选版本",
      message:
        import.meta.env.VITE_MOCK === 'true'
          ? "确认发布当前候选版本？发布后将保留独立的配置快照。"
          : demo
            ? "确认仅进行本次非生产演示发布？该演示评测不能作为生产来源证明。"
            : "确认将当前候选发布为正式版本？发布后可被业务系统调用。",
      confirmText: "发布",
    }))
  ) {
    environmentConfirmation.value = null;
    return;
  }
  if (!stillSelected()) return;
  await operation(async () => {
    const current = precheck.value;
    if (!current?.precheckId) throw new Error("请先重新预检并通过评测");
    if (!current.passed) throw new Error("当前预检尚未通过，请先处理检查结果");
    if (precheckStale.value) throw new Error("配置已变更，预检已过期，请重新预检");
    if (
      evaluationWorking.value ||
      evaluationNeedsCheck.value ||
      (evaluation.value &&
        (evaluation.value.status !== "ACCEPTED" ||
          evaluation.value.candidateSha256 !== current.candidateSha256 ||
          evaluation.value.draftRev !== current.draftRev))
    )
      throw Error("评测尚未完成或报告未重新绑定，请重新预检");
    const confirmation = buildEnvironmentConfirmation(current, environmentConfirmation.value);
    const pending = { requestNo: requestNo.value, candidateSha256: current.candidateSha256, draftRev: current.draftRev };
    rememberRelease(pending);
    releaseNotice.value = "";
    let receipt: PublishedPointer;
    try {
      receipt = await api(
        `/admin/apps/${code.value}/publish/commit`,
        "POST",
        {
          precheckId: current.precheckId,
          draftRev: current.draftRev,
          candidateSha256: current.candidateSha256,
          idempotencyRequestNo: requestNo.value,
          ...(confirmation ? { evaluationEnvironmentConfirmation: confirmation } : {}),
        },
        AbortSignal.timeout(30_000),
      );
    } catch (e: any) {
      if (!stillSelected()) return;
      if (!e?.status || e.status === 408 || e.status >= 500 || e.status < 400) {
        await readRelease();
        return;
      }
      rememberRelease(null);
      if (isGateRejection(e)) {
        // commit 复核豁免（撤销/过期）返回同一 409：预检结果已不可用，交给面板说明。
        gateBlocked.value = {
          status: e.status,
          code: e.code,
          message: e.message,
          traceId: e.traceId,
        };
        precheckStale.value = true;
        return;
      }
      throw e;
    } finally {
      environmentConfirmation.value = null;
    }
    if (!stillSelected()) return;
    const path = `/admin/apps/${encodeURIComponent(selectedCode)}`;
    const [readback, list] = await Promise.all([api<AppDetail>(path), api<any[]>(path + "/versions")]);
    if (!stillSelected()) return;
    if (!receipt?.versionNo || readback.currentVersionNo !== receipt.versionNo ||
        !list.some(row => row.versionNo === receipt.versionNo && row.candidateSha256 === current.candidateSha256 && row.draftRev === current.draftRev))
      throw new Error("发布回执已返回，在线版本与当前候选尚未核对。请刷新查看版本记录。");
    applyReleaseDetail(readback);
    versions.value = list;
    published.value = receipt;
    rememberRelease(null);
    precheckStale.value = true;
    success(confirmation ? "非生产版本已切换，宿主接入待验证" : "版本已切换，宿主接入待验证");
  });
}
async function lifecycle(action: string) {
  if (!await guardEdits()) return;
  const label = (
    { disable: "停用", enable: "启用", archive: "归档" } as Record<string, string>
  )[action];
  // F1-3：原生 confirm 清零，停用/启用/归档改走 DangerConfirm（启用非危险态）。
  if (
    !(await confirmDanger({
      title: `${label}应用`,
      message: `确认${label}应用？停用或归档后外部调用将不可用。`,
      confirmText: label,
      danger: action !== "enable",
    }))
  )
    return;
  await operation(async () => {
    await api(`/admin/apps/${code.value}/${action}`, "POST", {});
    await load();
  });
}
watch(() => route.fullPath, () => void load());

onMounted(() => void load());
</script>

<template>
  <PageHeader
    :title="app?.name || code || '智能体工作区'"
    eyebrow="智能体工作区"
    :subtitle="app?.description || '配置、调试、评测并发布这个智能体。'"
    :busy="busy"
    @refresh="guardedReload"
  />
  <el-dialog v-model="leaveDialog" title="有未保存内容" width="min(28rem,90vw)" @close="finishLeave('cancel')">
    <p>可以保存草稿后离开，也可以放弃本次编辑。</p>
    <template #footer><el-button @click="finishLeave('cancel')">取消</el-button><el-button @click="finishLeave('discard')">放弃并离开</el-button><el-button type="primary" @click="finishLeave('save')">保存并离开</el-button></template>
  </el-dialog>
  <el-dialog v-model="trialChoice" title="选择试用草稿" width="min(30rem,90vw)">
    <p>此页有未保存内容。可以先保存再试用，或保留当前编辑并试用服务器已保存的草稿。</p>
    <template #footer><el-button @click="trialChoice = false">取消</el-button><el-button @click="openTrial(false)">试用上次保存版</el-button><el-button type="primary" @click="openTrial(true)">保存并试用</el-button></template>
  </el-dialog>
  <el-drawer v-model="trialOpen" title="试用已保存草稿" size="min(58rem, 96vw)" destroy-on-close>
    <DebugPanel v-if="trialOpen" :key="code" :app-code="code" />
  </el-drawer>
  <PageError :error="error" :trace="trace" />
  <p v-if="precheck && !precheck.passed && !precheckStale" class="error" role="status">当前草稿预检未通过，请到评测与版本发布查看检查结果。</p>
  <div v-if="pendingRelease || releaseNotice" class="panel" role="status" aria-live="polite">
    <p v-if="releaseNotice">{{ releaseNotice }}</p>
    <template v-if="pendingRelease">
      <p>待核对的发布操作号 <code>{{ pendingRelease.requestNo }}</code></p>
      <el-button :disabled="busy" @click="operation(readRelease)">按操作号核对结果</el-button>
    </template>
  </div>
  <div v-if="!app && busy" class="panel"><el-skeleton :rows="8" animated /></div>
  <!-- F2-1 工作区壳层（前端稿 §5.2/§7.1）：顶部智能体头（名称/编码/状态/版本摘要/主要动作）
       + 左锚点导航 + 右内容区。锚点=既有面板分区（复用现有 API 与组件，不重写面板内部），
       key 即路由 tabMatch，点击切换定位、当前锚点高亮。 -->
  <div v-if="refreshKey" class="workspace">
    <header class="agent-head">
      <div class="agent-id">
        <span class="agent-name">{{ app.name }}</span>
        <span class="agent-code font-mono">{{ code }}</span>
        <span :class="['status', app.status]">{{ awaitingReceipt ? "提交待核对" : statusLabel(app.status) }}</span>
      </div>
      <div class="agent-versions muted">
        <span>草稿 {{ app.draftRev || "—" }}{{ dirty ? " · 有未保存内容" : !awaitingReceipt && app.status === "DRAFT" ? " · 待发布" : "" }}</span>
        <span aria-hidden="true">·</span>
        <span>{{
          awaitingReceipt ? "在线版本待核对" : app.currentVersionNo ? "已发布 v" + app.currentVersionNo : "尚未发布"
        }}</span>
      </div>
      <div class="actions">
        <span v-if="savedAt" class="muted">最近保存 {{ displayTime(savedAt) }}</span>
        <el-button v-if="tab === 'overview' || tab === 'orchestration/chat' || tab === 'orchestration/flow'" v-permission="'edit'" :disabled="busy || !!activeConflict" @click="dirty ? trialChoice = true : openTrial(false)">试用当前草稿</el-button>
        <el-button v-if="tab === 'overview' || tab === 'orchestration/chat' || tab === 'orchestration/flow'" :disabled="busy || !!activeConflict" @click="openHistory">比较与恢复</el-button>
        <el-button v-if="tab === 'overview' || tab === 'orchestration/chat' || tab === 'orchestration/flow'" type="primary" v-permission="'edit'" :disabled="busy || !dirty || !!activeConflict" @click="saveAll">保存草稿</el-button>
        <!-- 主要动作入口沿用发布链路的既有 check/commit（预检与提交发布），不新造 API。 -->
        <el-button :loading="busy" v-permission="'edit'" @click="check">预检</el-button>
        <!-- F3-5 checklist 联动：manifest 校验不过 → 提交发布禁用 + tooltip 指明首条 issue；
             禁用按钮不派发鼠标事件，hover 说明包一层 span 承接。 -->
        <el-tooltip
          v-if="canAuthorizeRelease"
          :disabled="!manifestBlocked"
          :content="manifestBlockHint || '提交发布'"
          placement="top"
        >
          <span class="commit-anchor">
            <el-button
              type="primary"
              :loading="busy"
              :disabled="manifestBlocked || awaitingReceipt"
              v-permission="'edit'"
              @click="commit"
              >提交发布</el-button
            >
          </span>
        </el-tooltip>
      </div>
    </header>
    <div class="workspace-body">
      <nav class="anchor-rail" aria-label="工作区锚点">
        <a
          v-for="[label, next] in [
            ['概览', ''],
            ...(supportsChat ? [['对话', 'chat'] as [string, string]] : []),
            ...(supportsChat && app.type === 'FLOW' ? [['对话配置', 'orchestration/chat'] as [string, string]] : []),
            ['编排', app.type === 'FLOW' ? 'orchestration/flow' : 'orchestration/chat'],
            ['调试', 'orchestration/debug'],
            ['评测与版本发布', 'orchestration/publish'],
            ['正式运行', 'run'],
            ['运行记录', 'runs'],
          ]"
          :key="next"
          :href="'#/apps/' + code + (next ? '/' + next : '')"
          :class="{ active: tab === (next || 'overview') }"
          >{{ label }}<span v-if="!next && manifestState.loaded && manifestState.issues.length"> · {{ manifestState.issues.length }} 项待修正</span></a
        >
      </nav>
      <section class="workspace-content page-scroll">
      <DraftHistoryDrawer v-if="history" :code="code" :online="app.currentVersionNo" :draft="history.draft" :baseline="history.baseline" :editable="auth.can('edit')" :from-version="historyFields" @restore="restoreFields" @close="history = null" />
      <DraftConflictPanel v-if="activeConflict" :conflict="activeConflict" @apply="applyConflict" @cancel="activeConflict = null"/>
      <p v-if="gateBlocked" class="error" role="alert">{{ gateBlocked.message }}</p>
      <AppOverviewPanel
        v-if="tab === 'overview' && refreshKey"
        :app="app"
        :code="code"
        :versions="versions"
        :busy="busy"
        :inert="busy || !!activeConflict"
        :guard-edits="guardEdits"
        :refresh-key="refreshKey"
        @lifecycle="lifecycle"
        @save-metadata="saveMetadata"
        @reload="load"
      />
      <!-- F3-5：概览 manifest 分区卡（卡面口径「概览 manifest 分区卡编辑」——紧跟概览分区同屏；
           :key=code 切换智能体时重挂载重读；校验状态经 validation-change 联动智能体头）。 -->
      <ManifestPanel
        v-if="tab === 'overview' && refreshKey && auth.can('edit')"
        ref="manifestPanelRef"
        :key="code"
        :code="code"
        :busy="busy"
        :precheck="precheck"
        @validation-change="onManifestState"
        @conflict="invalidateCandidate"
        @saved="onManifestSaved"
        @check="check"
      />
      <PortalConversation
        v-else-if="livePublishedChat && (tab === 'run' || (tab === 'chat' && !['DISABLED','ARCHIVED'].includes(app.status)))"
        :key="code"
        :app-code="code"
        session-id=""
      />
      <div v-else-if="!mockWorkspace && (tab === 'chat' || tab === 'run') && ['DISABLED','ARCHIVED'].includes(app.status)" class="panel" role="status">此应用已停用或归档，当前无法发起对话。</div>
      <AppRunPanel v-else-if="!mockWorkspace && tab === 'chat' && app.type === 'FLOW' && app.currentVersionNo" :app="app" :code="code" :versions="versions" />
      <DebugPanel v-else-if="!mockWorkspace && tab === 'chat' && auth.can('edit')" :key="code" :app-code="code" />
      <div v-else-if="!mockWorkspace && tab === 'chat'" class="panel" role="status">此应用尚未发布；试用已保存草稿需要编辑权限。</div>
      <AppChatPanel
        v-else-if="mockWorkspace && tab === 'chat'"
        :app-code="code"
        :app-name="app.name"
        :current-version-no="app.currentVersionNo"
        :mode="app.status === 'PUBLISHED' ? 'published' : 'draft'"
      />
      <ChatConfig
        v-else-if="tab === 'orchestration/chat'"
        :config="app.config"
        :app-code="code"
        :biz-category="app.bizCategory"
        :draft-rev="app.draftRev"
        ref="chatEditor"
        :inert="busy || !!activeConflict"
        @dirty="configDirty = $event"
        :save-error="configSaveError"
        @save="saveConfig"
      />
      <FlowDesigner
        v-else-if="tab === 'orchestration/flow' && flow?.definition"
        :read-only="!auth.can('edit')"
        :definition="flow.definition"
        :catalogs="catalogs"
        :app-code="code"
        :biz-category="app.bizCategory"
        :layout="flow.layout || {}"
        ref="flowEditor"
        :locked="busy || !!activeConflict"
        :inert="busy || !!activeConflict"
        @dirty="flowDirty = $event"
        :draft-rev="app.draftRev"
        @save="saveFlow"
      />
      <DebugPanel v-else-if="tab === 'orchestration/debug'" :key="code" :app-code="code" />
      <!-- F2-1：records/:runId 改独立路由 app-run-record（/apps/:code/records/:runId），
           不再内嵌在工作区 tab 里；运行记录锚点内的行链接跳该独立页并带面包屑返回。 -->
      <AppPublishPanel
        v-else-if="tab === 'orchestration/publish'"
        :app="app"
        :code="code"
        :busy="busy"
        :precheck="precheck"
        :online-digest="versions.find(row => row.versionNo === app.currentVersionNo)?.candidateSha256"
        :precheck-stale="precheckStale"
        :awaiting-receipt="awaitingReceipt"
        :published="published"
        :evaluation="evaluation"
        :evaluation-working="evaluationWorking"
        :evaluation-needs-check="evaluationNeedsCheck"
        :gate-blocked="gateBlocked"
        :is-admin="auth.roles.includes('ADMIN')"
        :environment-confirmed="environmentConfirmed"
        @environment-confirm="confirmEnvironment"
        @check="check"
        @commit="commit"
        @report="onEvaluationReport"
        @activity="evaluationActivity"
        @bind="check"
      />
      <AppChatPanel
        v-else-if="mockWorkspace && tab === 'run' && supportsChat"
        :app-code="code"
        :app-name="app.name"
        :current-version-no="app.currentVersionNo"
        mode="published"
      />
      <AppRunPanel
        v-else-if="tab === 'run'"
        :app="app"
        :code="code"
        :versions="versions"
      />
      <AppRunsPanel v-else-if="tab === 'runs'" :app-code="code" />
      </section>
    </div>
  </div>
</template>

<style scoped>
/* F2-1 工作区壳层高度模型（前端稿 §7.1）：智能体头 auto + body flex row
   （锚点列 auto 自身可滚 + 内容 .page-scroll 唯一滚动容器，min-height:0 贯穿高度链）。
   色板/间距/圆角只用 tokens 变量，不新增裸色值（红线）。 */
.workspace {
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.agent-head {
  flex-shrink: 0;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--sp-3);
  padding: var(--sp-3) var(--sp-4);
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  margin-bottom: var(--sp-4);
}
.agent-id {
  display: flex;
  align-items: center;
  gap: var(--sp-3);
  min-width: 0;
}
.agent-name {
  font-size: var(--text-module);
  font-weight: 650;
}
.agent-code {
  color: var(--muted);
  font-size: var(--text-meta);
}
.agent-versions {
  display: flex;
  align-items: center;
  gap: var(--sp-2);
  font-size: var(--text-meta);
}
/* F3-5：tooltip 承接层——禁用的提交发布按钮不派发鼠标事件，hover 说明由 span 接住。 */
.commit-anchor {
  display: inline-flex;
}
.workspace-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: row;
  gap: var(--sp-4);
}
/* 锚点导航列（§5.2：页内分区定位，不再平级 Tab）：自身可滚（§7.1 锚点列 auto），
   当前锚点高亮。 */
.anchor-rail {
  flex-shrink: 0;
  width: 9rem;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: var(--sp-1);
}
.anchor-rail a {
  padding: var(--sp-2) var(--sp-3);
  border-radius: var(--radius);
  color: var(--muted);
  white-space: nowrap;
}
.anchor-rail a.active {
  background: var(--surface-2);
  color: var(--ink);
  font-weight: 650;
}
/* 面板内容区=工作区内唯一滚动容器（.page-scroll 语义，min-height:0）；
   画布类面板（FlowDesigner 58vh/DebugPanel）不依赖容器滚动，布局不参与三级滚动。 */
.workspace-content {
  flex: 1;
  min-width: 0;
  min-height: 0;
}
</style>
