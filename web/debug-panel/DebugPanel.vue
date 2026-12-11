<script setup lang="ts">
import CodeViewer from "../shared/CodeViewer.vue";
import FlowDesigner from "../flow-designer/FlowDesigner.vue";
import NamedInputs from './NamedInputs.vue';
import { ref, computed, watch, onBeforeUnmount } from "vue";
import { resumePayload } from "./control";
import { mockRows, mockRules, type MockRow } from "./mock-rules";
import { streamEvents, applyEvent, executingNode, terminal, authorityFailure, type EventState } from "./events";
import { useAuth, useApi } from "../shared/api";
import { decodeRunStatus, record, protocolFailure, eventText } from '../shared/run-protocol';
import type { RunEvent, SnapshotEvent } from '../shared/run-protocol';
import { finalAnswer } from "../shared/content";
import AssistantAnswer from "../shared/components/AssistantAnswer.vue";
import { dictValue } from "../shared/dict";
import { inputFields } from "../shared/input-schema";
import { confirmDanger } from "../shared/components/DangerConfirm";
import StatusTag from "../shared/components/StatusTag.vue";
import { icon } from "../shared/icons";
import ToolCallCard from "../webapp/src/cards/ToolCallCard.vue";
import type { ToolCallView } from "../webapp/src/demo-flow";
const props = defineProps<{ appCode: string }>();
const auth = useAuth();
const api = useApi();
const session=auth.snapshot();
const observationStopped=ref(false);
const inputForm = ref<InstanceType<typeof NamedInputs>>();
const draft = ref<any>();
const allowTrialWrites = ref(false), trialChanged = ref(false);
const trialBinding = computed(() => {
  const saved = draft.value, identity = auth.user;
  if (!Number.isSafeInteger(saved?.draftRev) || saved.draftRev < 1 || !/^[a-f0-9]{64}$/.test(saved.candidateSha256)
      || !identity?.tenantId || !identity?.principalId) return null;
  return { draftRev: saved.draftRev, candidateSha256: saved.candidateSha256,
    tenantId: identity.tenantId, principalId: identity.principalId, allowWrites: allowTrialWrites.value };
});
const draftLoading = ref(false);
let draftSequence = 0;
let draftRequest = new AbortController();
const flow = ref<any>();
const inspector = ref<any>();
const mode = ref("FULL");
const breakpoints = ref<string[]>([]);
const mocks = ref<MockRow[]>([]);
const controlsBase = ref<any>({});
const controlsRevision = ref<number>();
async function controls(save = false) {
  const sequence = draftSequence;
  busy.value = true;
  error.value = "";
  try {
    if (save && controlsRevision.value === undefined)
      throw Error("请先载入当前控制版本");
    const data = await api(
      "/admin/debug-runs/" + runId.value + "/controls",
      save ? "PUT" : "GET",
      save
        ? {
            ...controlsBase.value,
            expectedRevision: controlsRevision.value,
            breakpoints: breakpoints.value,
            mocks: mockRules(mocks.value),
          }
        : undefined,
    );
    if (disposed || sequence !== draftSequence) return;
    controlsRevision.value = data.revision;
    controlsBase.value = data.controls;
    breakpoints.value = data.controls.breakpoints || [];
    mocks.value = mockRows(data.controls.mocks || []);
  } catch (e: any) {
    if (disposed || sequence !== draftSequence) return;
    controlsRevision.value = undefined;
    error.value = e.message;
  } finally {
    if (!disposed && sequence === draftSequence) busy.value = false;
  }
}
const runId = ref("");
const snapshot = ref<any>({});
// UIF-A3：单 spinner 队列——并发 run 只显示最新执行的节点。
const executing = ref<ReturnType<typeof executingNode>>(null);
// UIF-A4：节点状态/LAST RUN 双 Tab——点击节点行查看其最近一次运行结果。
// 数据源为状态接口已有的 nodeView（output/error/started_at/ended_at），只读展示。
const runsTab = ref("nodes");
const lastRunNode = ref<any>(null);
const runNodes = computed(() =>
  Object.entries(state.value.nodes).map(([node, status]) => {
    const detail = (snapshot.value.nodes || []).find(
      (n: any) => (n.nodeDefId || n.id) === node,
    );
    return { node, status, ...detail };
  }),
);
function tryParse(value: any) {
  if (typeof value !== "string") return value;
  try {
    return JSON.parse(value);
  } catch {
    return value;
  }
}
const state = ref<EventState>({ watermark: '0', events: [], nodes: {} });
const error = ref("");
const busy = ref(false);
const connected = ref(false);
let controller: AbortController;
let timer: ReturnType<typeof setTimeout>;
let disposed = false;
let retry = 0;
async function restore() {
  const id = runId.value, sequence = draftSequence;
  const result = await api(`/admin/debug-runs/${id}/status`, 'GET', undefined, undefined, decodeRunStatus);
  if (disposed || sequence !== draftSequence || id !== runId.value) return;
  snapshot.value = result;
  state.value = {
    watermark: snapshot.value.eventsWatermark,
    events: snapshot.value.events || [],
    nodes: Object.fromEntries(
      (snapshot.value.nodes || []).map((n: any) => [
        n.nodeDefId || n.id,
        n.status,
      ]),
    ),
  };
  // U05 对话式试运行：状态快照（含 diagnostics.toolCalls=engine.tool_call 投影）→ 当前轮消息卡。
  syncTurn();
}
async function connect() {
  if (disposed || !session.current()||observationStopped.value||!runId.value) return;
  const id = runId.value, sequence = draftSequence;
  const current = () => !disposed && session.current()&&sequence === draftSequence && id === runId.value;
  try {
    await restore();
    if (!current() || terminal(snapshot.value.status)) return;
    controller = new AbortController();
    connected.value = true;
    await streamEvents(
      `/admin/runs/${runId.value}/events`,
      () => auth.token,
      state.value.watermark,
      (e) => {
        if (!current()) return;
        if (e.type === 'stream_reset') { controller?.abort(); void restore().catch(observationError); return; }
        if (e.type === 'stream_status') return;
        const data = record(e.data);
        const instanceId = data?.nodeInstanceId;
        const node = (typeof instanceId === 'string' || typeof instanceId === 'number')
          ? snapshot.value.nodes?.find((n: any) => String(n.nodeInstanceId) === String(instanceId))
          : undefined;
        const defId = typeof data?.nodeDefId === 'string' ? data.nodeDefId : node?.nodeDefId;
        state.value = applyEvent(state.value, e, defId);
        // UIF-A3：并发执行只保留最新节点 spinner（seq 乱序/旧完成事件不抖动 UI）。
        executing.value = executingNode(executing.value, e, defId);
        // U05 对话式试运行：CHUNK 增量拼助手气泡；RUN_FINISHED 带终局输出即定格最终回答。
        // 事件状态机的消费路径与旧调试视图完全一致（同 applyEvent/executingNode），仅多一份呈现投影。
        if (e.type === "CHUNK" || e.type === "chunk") {
          const turn = currentTurn();
          if (turn) turn.text += eventText(e.data) || "";
        }
        if (e.type === "RUN_FINISHED" && data?.output !== undefined) applyFinal(data?.output);
        // 工具调用完成/失败 → 回读权威状态刷新工具调用卡（engine.tool_call 投影）。
        if (e.type === "TOOL_CALL_FINISHED" || e.type === "TOOL_CALL_FAILED")
          void restore().catch(observationError);
        retry = 0;
        if (
          e.type === "WAITING_STEP" ||
          e.type === "WAITING_APPROVAL" ||
          e.type === "RUN_FINISHED"
        )
          void restore().catch(observationError);
      },
      controller.signal,
      () => {
        if (current()) auth.invalidate(session.generation);
      },
      session,
    );
  } catch (e: any) {
    if(current())observationError(e);
  } finally {
    if (current()) connected.value = false;
    if (current() && !observationStopped.value&&!terminal(snapshot.value.status))
      timer = setTimeout(connect, Math.min(30000, 1000 * 2 ** retry++));
  }
}
function observationError(e:any){
  if(disposed||!session.current()||e.name==='AbortError')return;
  if(authorityFailure(e)||protocolFailure(e)){observationStopped.value=true;controller?.abort();clearTimeout(timer);}
  error.value=e.message+(observationStopped.value?'；请手动重新连接观察。':'；正在恢复权威状态。');
}
async function refreshStatus(){try{await restore();}catch(e){observationError(e);}}
function reconnect(){if(disposed||!session.current())return;observationStopped.value=false;error.value='';void connect();}
// ── U05 对话式试运行（呈现层）：turns=本地消息流投影；事件链路/状态机完全复用旧调试视图。 ──
type Turn = {
  runId: string;
  inputText: string;
  text: string;
  warning: string;
  status: string;
  tools: ToolCallView[];
};
const turns = ref<Turn[]>([]);
const advancedOpen = ref<string[]>([]);
function currentTurn(): Turn | undefined {
  const turn = turns.value.at(-1);
  return turn && turn.runId === runId.value ? turn : undefined;
}
function statusLabelOf(status: unknown): string {
  return typeof status === "string" && status ? dictValue("run.status", status) : "";
}
/** 参数摘要（折叠态单行）：k=v 串，超长截断（同 webapp demo-flow 摘要口径）。 */
function summarizeArgs(args: unknown): string {
  const fields = record(args);
  const text = Object.entries(fields ?? {})
    .map(([k, v]) => `${k}=${typeof v === "string" ? v : JSON.stringify(v)}`)
    .join(", ");
  return text.length > 40 ? `${text.slice(0, 40)}…` : text;
}
/** engine.tool_call 投影行（diagnostics.toolCalls）→ 工具调用卡视图；字段一一对应。 */
function toolViewOf(call: any): ToolCallView {
  const args = record(call?.args) ? call.args : {};
  const result = call?.result;
  return {
    name: String(call?.skillCode ?? call?.id ?? "tool"),
    paramsSummary: summarizeArgs(args),
    state: String(call?.status ?? "RUNNING"),
    stateLabel: statusLabelOf(call?.status),
    params: args,
    result:
      result === undefined || result === null
        ? undefined
        : typeof result === "string"
          ? result
          : JSON.stringify(result, null, 2),
  };
}
/** 状态快照 → 当前轮：工具调用卡来自 diagnostics.toolCalls（engine.tool_call 权威投影），
 *  终局时按快照定格最终回答（成功运行不得渲染成失败）。 */
function syncTurn() {
  const turn = currentTurn();
  if (!turn) return;
  turn.status = String(snapshot.value.status ?? "");
  const diag = record(snapshot.value.diagnostics);
  const calls = Array.isArray(diag?.toolCalls) ? diag!.toolCalls : [];
  turn.tools = calls.map(toolViewOf);
  if (terminal(turn.status)) applyFinal(snapshot.value.output);
}
/** 终局回答定格（同 Chat.vue terminalOutput 口径）：失败/取消优先展示 error，
 *  PG 默认空对象不算可用输出；无可用输出时给兜底文案，不覆盖增量。 */
function applyFinal(output: unknown) {
  const turn = currentTurn();
  if (!turn) return;
  const available = (value: unknown) =>
    value !== undefined && value !== null &&
    (typeof value !== "object" || Object.keys(value).length > 0);
  let source = output;
  if (snapshot.value.status === "FAILED" || snapshot.value.status === "CANCELLED") {
    if (available(snapshot.value.error)) source = snapshot.value.error;
    else if (!available(output))
      source = snapshot.value.status === "FAILED" ? "运行失败" : "运行已取消";
  }
  const answer = finalAnswer(source);
  turn.text = answer.text;
  turn.warning = answer.warning;
}
/** 底部输入框：单字符串声明字段或未声明 Schema（raw JSON）两个场景可对话式发送。 */
const chatDraft = ref("");
const chatDeclaration = computed(() =>
  draft.value
    ? draft.value.type === "FLOW"
      ? draft.value.definition?.inputs
      : (draft.value.config?.inputSchema ?? draft.value.config?.inputs ?? draft.value.inputSchema)
    : undefined,
);
const chatField = computed(() => {
  if (chatDeclaration.value === undefined) return null;
  const fields = inputFields(chatDeclaration.value);
  return fields.length === 1 && String(fields[0].type) === "string" ? fields[0] : null;
});
const chatReady = computed(() => !!draft.value && (chatDeclaration.value === undefined || !!chatField.value));
function summarizeInput(inputs: Record<string, unknown>): string {
  const text = JSON.stringify(inputs);
  return text.length > 200 ? `${text.slice(0, 200)}…` : text;
}

// ── U11（T-U11 #8）：事件流按类型渲染（消息=气泡行 / tool=ToolCallCard 行 / 生命周期=灰条），
//    原始 JSON 收进行级展开。
const TOOL_EVENT_TYPES = new Set(["TOOL_CALL_STARTED", "TOOL_CALL_FINISHED", "TOOL_CALL_FAILED"]);
const MESSAGE_EVENT_TYPES = new Set(["CHUNK", "chunk", "MESSAGE"]);
type EventKind = "message" | "tool" | "lifecycle";
type StreamGroup = {
  key: string;
  kind: EventKind;
  /** 事件原始类型（生命周期灰条右侧等宽展示）。 */
  type: string;
  label: string;
  text: string;
  raw: string;
  tool?: ToolCallView;
};
function eventLabel(type: string): string {
  return dictValue("engine.event", type);
}
function eventKind(type: string): EventKind {
  if (TOOL_EVENT_TYPES.has(type)) return "tool";
  if (MESSAGE_EVENT_TYPES.has(type)) return "message";
  return "lifecycle";
}
/** 生命周期/tool 行单行摘要（节点/技能/状态/错误消息）。 */
function eventSummary(type: string, data: unknown): string {
  const fields = record(data);
  if (!fields) return "";
  const parts: string[] = [];
  if (fields.nodeDefId) parts.push(`节点 ${String(fields.nodeDefId)}`);
  if (fields.nodeInstanceId !== undefined && fields.nodeInstanceId !== fields.nodeDefId)
    parts.push(`实例 ${String(fields.nodeInstanceId)}`);
  if (fields.skillCode) parts.push(`技能 ${String(fields.skillCode)}`);
  if (typeof fields.status === "string" && fields.status)
    parts.push(statusLabelOf(fields.status) || fields.status);
  const message =
    typeof fields.message === "string" ? fields.message : record(fields.error)?.message;
  if (typeof message === "string" && message) parts.push(message);
  return parts.join(" · ");
}
function toolViewOfEvent(type: string, data: unknown): ToolCallView {
  const fields = record(data) ?? {};
  const args = record(fields.args) ?? {};
  const state =
    type === "TOOL_CALL_FAILED" ? "FAILED" : type === "TOOL_CALL_FINISHED" ? "SUCCEEDED" : "RUNNING";
  const result = fields.result;
  return {
    name: String(fields.skillCode ?? fields.id ?? eventLabel(type)),
    paramsSummary: summarizeArgs(args),
    state,
    stateLabel: statusLabelOf(state) || state,
    params: args,
    result:
      result === undefined || result === null
        ? undefined
        : typeof result === "string"
          ? result
          : JSON.stringify(result, null, 2),
  };
}
/** 全部事件 → 视图模型；相邻输出增量合并为一条气泡（与消息流呈现一致）。
 *  events 为 RunEvent | SnapshotEvent 联合（快照恢复 vs 流式追加）：取值统一收窄。 */
function eventViewOf(e: RunEvent | SnapshotEvent, index: number): { type: string; seq: string; data: unknown } {
  const anyEvent = e as Record<string, unknown>;
  const type = typeof anyEvent.type === "string" ? anyEvent.type : "";
  const data = anyEvent.data !== undefined ? anyEvent.data : anyEvent.payload;
  return { type, seq: typeof anyEvent.seq === "string" ? anyEvent.seq : String(index), data };
}
const streamGroups = computed<StreamGroup[]>(() => {
  const groups: StreamGroup[] = [];
  const events = state.value.events || [];
  events.forEach((e, index) => {
    const view = eventViewOf(e, index);
    const kind = eventKind(view.type);
    const raw = JSON.stringify(tryParse(view.data) ?? view.data, null, 2);
    const last = groups.at(-1);
    if (kind === "message" && last && last.kind === "message") {
      last.text += eventText(view.data) || "";
      last.raw += `\n---- seq ${view.seq} ----\n` + raw;
      return;
    }
    groups.push({
      key: view.seq,
      kind,
      type: view.type,
      label: eventLabel(view.type),
      text: kind === "message" ? eventText(view.data) || "" : eventSummary(view.type, view.data),
      raw,
      tool: kind === "tool" ? toolViewOfEvent(view.type, view.data) : undefined,
    });
  });
  return groups;
});
/** 挂起检查器键值表（T-U11 #8：paused 用键值表+CodeViewer，替代裸 pre）。 */
const pausedRows = computed(() =>
  Object.entries(snapshot.value.paused ?? {}).map(([key, value]) => ({
    key,
    value: typeof value === "string" ? value : JSON.stringify(value),
  })),
);
/** 运行入口（对话式与高级共用 start()，POST 载荷同构：appCode/mode/inputs/breakpoints/mocks）：
 *  - 对话场景（未声明 Schema 或单字符串字段）：输入框内容直接组输入对象提交（与高级表单
 *    collect() 产出的同名字段同构）；
 *  - 结构化场景：按「高级调试」输入表单当前值提交（面板未展开时给出指引），用户气泡以
 *    紧凑 JSON 呈现实际载荷。 */
async function runChat() {
  if (busy.value || !draft.value) return;
  const text = chatDraft.value.trim();
  if (chatReady.value && text) {
    const inputs = chatField.value ? { [chatField.value.name]: text } : { message: text };
    if (await start(text, inputs) && chatDraft.value.trim() === text) chatDraft.value = "";
    return;
  }
  if (!inputForm.value) {
    error.value = "该应用声明了结构化输入：请先展开「高级调试」填写输入表单后再运行。";
    return;
  }
  try {
    const inputs = inputForm.value.collect() as Record<string, unknown>;
    await start(inputs && Object.keys(inputs).length ? summarizeInput(inputs) : "", inputs);
  } catch (e: any) {
    error.value = e?.message ?? String(e);
  }
}
async function action(action: string) {
  const sequence = draftSequence;
  busy.value = true;
  try {
    const p = snapshot.value.paused;
    if (!p) throw new Error("当前没有可放行的挂起节点，请刷新状态");
    await api(
      `/admin/debug-runs/${runId.value}/resume`,
      "POST",
      resumePayload(p, action, crypto.randomUUID()),
    );
    if (!disposed && sequence === draftSequence) await restore();
  } catch (e: any) {
    if (!disposed && sequence === draftSequence) error.value = e.message;
  } finally {
    if (!disposed && sequence === draftSequence) busy.value = false;
  }
}
async function cancel() {
  // U11（卡面 §2.4）：原生 confirm 清零——高危动作走 DangerConfirm（后果说明+红色确认钮）。
  const ok = await confirmDanger({
    title: "终止调试运行",
    message: "终止后本次调试不能继续，未完成的节点执行会被取消；确认终止？",
    confirmText: "终止运行",
  });
  if (!ok) return;
  const sequence = draftSequence;
  try {
    await api(`/admin/debug-runs/${runId.value}/cancel`, "POST");
    if (!disposed && sequence === draftSequence) await restore();
  } catch (e: any) {
    if (!disposed && sequence === draftSequence) error.value = e.message;
  }
}
async function inspect(kind: string) {
  const sequence = draftSequence;
  try {
    const p = snapshot.value.paused;
    const result = await api(
      kind === "prompt"
        ? "/admin/debug-runs/" +
            runId.value +
            "/node/" +
            p.nodeInstanceId +
            "/prompt"
        : "/admin/debug-runs/" + runId.value + "/variables",
    );
    if (!disposed && sequence === draftSequence) inspector.value = result;
  } catch (e: any) {
    if (!disposed && sequence === draftSequence) error.value = e.message;
  }
}
async function start(inputText = "", inputsOverride?: Record<string, unknown>) {
  if (busy.value || !draft.value || !trialBinding.value || trialChanged.value) return false;
  const code = props.appCode, sequence = draftSequence;
  busy.value = true;
  error.value = "";
  try {
    controller?.abort();
    clearTimeout(timer);
    // 输入来源：对话式入口直接带输入对象；高级入口回退既有 collect()（载荷同构）。
    const inputs = inputsOverride ?? (inputForm.value ? inputForm.value.collect() : {});
    const result = await api("/admin/debug-runs", "POST", {
      appCode: code,
      mode: mode.value,
      inputs,
      breakpoints: breakpoints.value,
      mocks: mockRules(mocks.value),
      draftTrial: trialBinding.value,
    });
    if (disposed || sequence !== draftSequence) return;
    controlsRevision.value=undefined;controlsBase.value={};
    runId.value = result.runId;
    observationStopped.value=false;
    turns.value.push({
      runId: String(result.runId),
      inputText,
      text: "",
      warning: "",
      status: "",
      tools: [],
    });
    void connect();
    return true;
  } catch (e: any) {
    if (!disposed && sequence === draftSequence) {
      error.value = e.message;
      trialChanged.value = e.code === "DRAFT_TRIAL_CHANGED";
    }
    return false;
  } finally {
    if (!disposed && sequence === draftSequence) busy.value = false;
  }
}
function loadDraft() {
  const sequence = ++draftSequence;
  draftRequest.abort(); draftRequest = new AbortController();
  controller?.abort(); clearTimeout(timer);
  connected.value = false; retry = 0; inspector.value = undefined; controlsRevision.value = undefined; controlsBase.value = {};
  breakpoints.value = []; mocks.value = [];
  allowTrialWrites.value = false; trialChanged.value = false;
  draft.value = undefined; flow.value = undefined; draftLoading.value = true; busy.value = false; error.value = '';
  runId.value = ''; snapshot.value = {}; state.value = {watermark:'0',events:[],nodes:{}};
  turns.value = []; chatDraft.value = ""; // U05：换应用清空对话投影（运行事实仍在运行记录）。
  void api("/admin/apps/" + encodeURIComponent(props.appCode), 'GET', undefined, draftRequest.signal)
    .then((a) => {
      if (disposed || sequence !== draftSequence) return;
      if (!a.draftId) throw Error('草稿信息缺少标识，请刷新应用后重试');
      draft.value = a;
      if (a.type === "FLOW")
        flow.value = { definition: a.definition, layout: a.layout };
    })
    .catch((e) => { if (!disposed && sequence === draftSequence && e.name !== 'AbortError') error.value = e.message; })
    .finally(() => { if (!disposed && sequence === draftSequence) draftLoading.value = false; });
  // A new workspace never restores the previous identity's selected run.
  observationStopped.value=false;
}
watch(() => props.appCode, loadDraft, {immediate:true});
function reloadTrial() {
  const unsent = chatDraft.value;
  loadDraft();
  chatDraft.value = unsent;
}
onBeforeUnmount(() => {
  disposed = true;
  draftSequence++; draftRequest.abort();
  controller?.abort();
  clearTimeout(timer);
});
</script>
<template>
  <div class="debug-chat">
    <div class="row debug-header">
      <div>
        <h2>调试预览</h2>
        <span class="muted"
          >草稿运行与正式运行隔离，离开页面不会终止任务。输入问题直接试运行；单步、断点等高级能力收在下方「高级调试」。</span
        >
      </div>
    </div>
    <p v-if="draftLoading" class="muted" role="status">正在载入草稿输入…</p>
    <div v-else-if="!draft" class="row"><el-button @click="loadDraft">重新载入草稿</el-button></div>
    <section v-else-if="trialBinding" class="trial-binding" aria-label="试用范围">
      <p>已保存草稿 {{trialBinding.draftRev}} · 当前登录身份 {{auth.user?.name || auth.user?.displayName || trialBinding.principalId}}</p>
      <details><summary>查看草稿摘要与身份</summary><p>{{trialBinding.candidateSha256}}</p><p>租户 {{trialBinding.tenantId}} · 主体 {{trialBinding.principalId}}</p></details>
      <label><input type="checkbox" v-model="allowTrialWrites" :disabled="busy || trialChanged"/> 允许本次试用请求写入（仍需独立审批）</label>
      <el-button v-if="trialChanged" @click="reloadTrial">重新载入并核对草稿</el-button>
    </section>
    <p v-else role="alert">无法核对已保存草稿或当前试用身份。请重新登录或载入草稿。</p>
    <!-- U05 对话式试运行：默认视图=消息流（用户气泡+助手气泡+工具调用卡+挂起卡）。 -->
    <div class="chat-flow" aria-label="试运行消息流">
      <template v-for="turn in turns" :key="turn.runId">
        <article class="bubble user">
          <small>你</small>
          <p class="bubble-text">{{ turn.inputText }}</p>
        </article>
        <template v-if="turn.text || turn.warning || turn.tools.length || turn.status">
          <ToolCallCard v-for="(view, i) in turn.tools" :key="turn.runId + ':' + i" :view="view" />
          <article class="bubble assistant">
            <small>智能体 · {{ statusLabelOf(turn.status) || "运行中" }}</small>
            <p v-if="turn.warning" class="output-warning" role="status">{{ turn.warning }}</p>
            <AssistantAnswer v-if="turn.text" :text="turn.text" :streaming="!terminal(turn.status)" />
            <span v-else-if="!terminal(turn.status)" class="muted" role="status">正在处理 ▍</span>
          </article>
        </template>
      </template>
      <div v-if="snapshot.paused && currentTurn()" class="pause-card" role="alert">
        <strong>运行已挂起 · {{ snapshot.paused.nodeInstanceId }}</strong>
        <p class="muted">节点等待放行；也可在「高级调试 → 挂起检查器」查看完整请求与变量。</p>
        <div class="row">
          <el-button
            v-for="a in snapshot.paused.allowedActions?.filter((x: string) => x !== 'CANCEL')"
            :key="a"
            :disabled="busy"
            v-permission="'edit'"
            @click="action(a)"
            >{{
              a === "NEXT_NODE"
                ? "执行本节点"
                : a === "RUN_TO_BREAKPOINT"
                  ? "运行到断点"
                  : "运行到结束"
            }}</el-button>
        </div>
      </div>
      <p v-if="!turns.length && !draftLoading" class="muted flow-empty">
        在下方输入问题并运行，即以草稿配置试运行一轮对话；工具调用、单步与断点能力不受影响。
      </p>
    </div>
    <div v-if="error" class="error" role="alert">{{ error }}</div>
    <el-button v-if="observationStopped" @click="reconnect">重新连接观察</el-button>
    <div v-if="snapshot.status === 'FAILED'" class="error" role="alert">
      运行失败：{{
        snapshot.error?.message ||
        snapshot.error?.code ||
        snapshot.nodes?.find((n: any) => n.status === "FAILED")?.error?.message ||
        "请查看节点错误详情"
      }}。检查输入、来源权限和技能版本后可重新开始调试。
    </div>
    <!-- 运行状态条（精简）：runId/状态（StatusTag 双通道）/连接游标 + 刷新/终止；放行动作已前移到消息流挂起卡。 -->
    <div v-if="runId" class="run-strip">
      <span class="font-mono">{{ runId }}</span>
      <StatusTag domain="run.status" :value="String(snapshot.status || '')" :label="statusLabelOf(snapshot.status) || String(snapshot.status || '')" />
      <span v-if="executing" class="status RUNNING" role="status"
        >执行中 · {{ executing.node }}</span
      >
      <span class="muted"
        >{{ connected ? "事件已连接" : "事件未连接" }} · 游标
        {{ state.watermark }}</span
      >
      <span class="strip-actions">
        <el-button @click="refreshStatus"
          ><svg class="strip-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" v-html="icon('refresh')"></svg>刷新状态</el-button
        >
        <el-button type="danger" plain v-permission="'edit'" @click="cancel"
          >终止</el-button
        >
      </span>
    </div>
    <!-- U05 高级调试收纳：单步/断点/技能 Mock/NamedInputs/挂起检查器/画布/节点状态/事件输出
         —— 高级能力一个不少，只是折叠收纳；数据链路与旧调试视图共用同一 state 与 SSE 解析。
         展开才挂载内容（NamedInputs 的测试输入列表按需拉取，默认对话视图零额外请求）。 -->
    <el-collapse v-model="advancedOpen" class="advanced">
      <el-collapse-item title="高级调试（输入 / 单步 / 断点与 Mock / 检查器 / 事件）" name="advanced">
        <div v-if="advancedOpen.includes('advanced')" class="advanced-body">
        <div class="row">
          <el-radio-group v-model="mode"
            ><el-radio-button value="FULL">全量</el-radio-button
            ><el-radio-button value="STEP">单步</el-radio-button></el-radio-group
          ><span class="muted">单步模式下运行将在断点/每节点前挂起，放行动作出现在消息流挂起卡。</span>
        </div>
        <NamedInputs v-if="draft" :key="appCode + ':' + draft.draftId" ref="inputForm" :app-code="appCode" :draft-id="draft.draftId" :declaration="draft.type === 'FLOW' ? draft.definition?.inputs : (draft.config?.inputSchema ?? draft.config?.inputs ?? draft.inputSchema)" />
        <el-button v-else-if="!draftLoading" @click="loadDraft">重新载入草稿</el-button>
        <details>
          <summary>断点与技能 Mock</summary>
          <p class="muted">
            规则仅影响本次调试。运行中修改须先载入控制版本，再保存后续节点规则。
          </p>
          <el-select
            v-model="breakpoints"
            multiple
            placeholder="选择断点节点"
            aria-label="断点节点"
            ><el-option
              v-for="n in flow?.definition?.nodes || []"
              :key="n.id"
              :value="n.id"
              :label="n.name || n.id"
          /></el-select>
          <div v-for="(m, i) in mocks" :key="i" class="row">
            <el-input
              v-model="m.skillCode"
              placeholder="技能编码"
              aria-label="Mock 技能编码"
            /><el-select v-model="m.mode" aria-label="Mock 模式"
              ><el-option value="FIXED" label="固定响应" /><el-option
                value="LAST_REAL"
                label="复用最近真实结果" /></el-select
            ><el-input
              v-if="m.mode === 'FIXED'"
              v-model="m.response"
              type="textarea"
              placeholder="固定响应 JSON"
              aria-label="Mock 固定响应"
            />
            <div v-if="m.mode === 'LAST_REAL'">
              <p class="muted">
                由服务端匹配当前身份、参数、技能版本及合同。无匹配结果会报错，不发起真实业务调用。
              </p>
              <details>
                <summary>高级：指定来源调用（可省略）</summary>
                <el-input-number
                  v-model="m.sourceCallId"
                  :min="1"
                  :precision="0"
                  aria-label="来源调用标识"
                  placeholder="自动匹配"
                />
              </details>
            </div>
            <el-button @click="mocks.splice(i, 1)">移除</el-button>
          </div>
          <el-button
            @click="mocks.push({ skillCode: '', response: '{}', mode: 'FIXED' })"
            >添加技能 Mock</el-button
          >
          <template v-if="runId && !terminal(snapshot.status)"
            ><el-button :loading="busy" @click="controls()">载入当前控制</el-button
            ><el-button
              :loading="busy"
              v-permission="'edit'"
              @click="controls(true)"
              >保存调试控制</el-button
            ><span class="muted"
              >版本 {{ controlsRevision ?? "未载入" }}</span
            ></template
          >
        </details>
        <template v-if="runId">
          <FlowDesigner
            v-if="flow?.definition"
            :definition="flow.definition"
            :layout="flow.layout || {}"
            :states="state.nodes"
            :run-nodes="snapshot.nodes || []"
            read-only
          />
          <div v-if="snapshot.paused">
            <h3>挂起检查器</h3>
            <el-button @click="inspect('prompt')">查看完整请求</el-button
            ><el-button @click="inspect('variables')">查看变量</el-button>
            <!-- U11（T-U11 #8）：paused 检查器改键值表 + CodeViewer（裸 pre 移除）。 -->
            <el-table v-if="pausedRows.length" :data="pausedRows" size="small" class="paused-table">
              <el-table-column prop="key" label="字段" min-width="150">
                <template #default="{ row }"><code class="paused-key">{{ row.key }}</code></template>
              </el-table-column>
              <el-table-column label="值" min-width="280">
                <template #default="{ row }"><code class="paused-value">{{ row.value }}</code></template>
              </el-table-column>
            </el-table>
            <CodeViewer
              v-if="inspector"
              :content="JSON.stringify(inspector, null, 2)"
            />
            <CodeViewer
              :content="JSON.stringify(snapshot.paused, null, 2)"
            />
          </div>
          <el-tabs v-model="runsTab">
            <el-tab-pane label="节点状态" name="nodes"
              ><el-table
                :data="runNodes"
                highlight-current-row
                @row-click="(row: any) => (lastRunNode = row)"
                ><el-table-column prop="node" label="节点" /><el-table-column label="状态"
                  ><template #default="{ row }"
                    ><StatusTag domain="node.status" :value="String(row.status || '')" :label="statusLabelOf(row.status) || String(row.status || '')" /></template
                  ></el-table-column
                ></el-table
              ></el-tab-pane
            ><el-tab-pane :label="lastRunNode ? 'LAST RUN · ' + lastRunNode.node : 'LAST RUN'" name="lastRun"
              ><p class="muted" role="status">
                最近一次运行的节点级输入输出（来自持久执行记录，只读）。
              </p>
              <template v-if="lastRunNode">
                <h3>节点 {{ lastRunNode.node }} · {{ lastRunNode.status }}</h3>
                <p v-if="lastRunNode.error && lastRunNode.error !== '{}'" class="error-text" role="alert">
                  {{ lastRunNode.error }}
                </p>
                <CodeViewer
                  :content="
                    JSON.stringify(
                      {
                        output: tryParse(lastRunNode.output),
                        error: tryParse(lastRunNode.error),
                        startedAt: lastRunNode.started_at,
                        endedAt: lastRunNode.ended_at,
                      },
                      null,
                      2,
                    )
                  "
                />
              </template>
              <p v-else class="muted">在“节点状态”页点击任一行查看其最近运行结果。</p></el-tab-pane
            ></el-tabs
          ><el-collapse
            ><el-collapse-item title="事件与输出" name="events">
              <!-- U11（T-U11 #8）：事件流按类型渲染——消息类=气泡行（相邻输出增量合并）、
                   tool/call 与 tool/result=ToolCallCard 样式行、生命周期=灰条；
                   原始 JSON 收进每行「JSON」行级展开；输出/错误/版本引用仍以 CodeViewer 收尾。 -->
              <div class="event-stream" aria-label="事件流（按类型渲染）">
                <template v-for="group in streamGroups" :key="group.key">
                  <article v-if="group.kind === 'message'" class="bubble assistant event-bubble">
                    <small>{{ group.label }}</small>
                    <p class="bubble-text">{{ group.text }}</p>
                    <details class="event-raw">
                      <summary>JSON</summary>
                      <pre>{{ group.raw }}</pre>
                    </details>
                  </article>
                  <div v-else-if="group.kind === 'tool' && group.tool" class="event-tool">
                    <ToolCallCard :view="group.tool" />
                    <details class="event-raw">
                      <summary>JSON</summary>
                      <pre>{{ group.raw }}</pre>
                    </details>
                  </div>
                  <div v-else class="event-lifecycle">
                    <span class="event-dot" aria-hidden="true"></span>
                    <span class="event-life-label">{{ group.label }}</span>
                    <span v-if="group.text" class="event-life-summary muted">{{ group.text }}</span>
                    <span class="event-life-type font-mono">{{ group.type }}</span>
                    <details class="event-raw">
                      <summary>JSON</summary>
                      <pre>{{ group.raw }}</pre>
                    </details>
                  </div>
                </template>
                <p v-if="!streamGroups.length" class="muted">本次运行还没有事件。</p>
              </div>
              <CodeViewer
                :content="
                  JSON.stringify(
                    {
                      output: snapshot.output,
                      error: snapshot.error,
                      versionRefs: snapshot.versionRefs,
                    },
                    null,
                    2,
                  )
                "
              />
            </el-collapse-item></el-collapse
          >
        </template>
        </div>
      </el-collapse-item>
    </el-collapse>
    <!-- 底部输入框 + 运行（全量调试模式默认；单步经高级面板切换，运行入口共用 start()）。 -->
    <div class="chat-bar">
      <el-input
        v-model="chatDraft"
        type="textarea"
        :rows="2"
        :disabled="!chatReady"
        :placeholder="
          chatReady
            ? '输入试运行内容，Enter 运行；Shift+Enter 换行'
            : '该应用声明了结构化输入：请在「高级调试」的输入表单填写后运行'
        "
        aria-label="试运行输入"
        @keydown.enter.exact.prevent="runChat"
      /><el-button
        type="primary"
        :loading="busy"
        :disabled="!trialBinding || trialChanged || (!!runId && !terminal(snapshot.status))"
        v-permission="'edit'"
        @click="runChat"
        >运行</el-button
      >
      <span v-if="mode === 'STEP'" class="badge step">单步模式</span>
    </div>
  </div>
</template>
<style scoped>
@media(max-width:600px){.debug-header{flex-direction:column;align-items:stretch;gap:1rem}.debug-header .actions{justify-content:space-between;flex-wrap:wrap;gap:.75rem}.debug-header .el-radio-group{display:inline-flex;flex-wrap:nowrap}.debug-header .el-button{min-height:44px}}
@media(max-width:600px){
  .debug-chat > .row:not(.debug-header){flex-direction:column;align-items:stretch}
  .debug-chat > .row:not(.debug-header) > div{min-width:0;overflow-wrap:anywhere}
  .debug-chat > .row:not(.debug-header) .actions{flex-wrap:wrap}
  /* The read-only graph needs real canvas width before X6 can fit the nodes. */
  .debug-chat :deep(.canvas-layout){grid-template-columns:minmax(0,1fr);min-width:0}
  .debug-chat :deep(.canvas),.debug-chat :deep(.properties-panel){min-width:0;max-width:100%}
}
/* U05 对话式试运行布局：消息流区固定高度内滚（画布类面板同口径，不占用 page-scroll）；底部输入条常驻。 */
.debug-chat {
  display: grid;
  gap: var(--sp-3, 0.75rem);
  min-width: 0;
}
.trial-binding { min-width:0; display:grid; gap:.4rem; padding:.6rem 0; }
.trial-binding p { margin:0; overflow-wrap:anywhere; }
.trial-binding summary { cursor:pointer; }
.chat-flow {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--bg);
  padding: var(--sp-3, 0.75rem);
  height: clamp(16rem, 46vh, 34rem);
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: var(--sp-2, 0.5rem);
}
.flow-empty {
  margin: auto;
  text-align: center;
}
.bubble {
  padding: var(--sp-2, 0.5rem) var(--sp-3, 0.75rem);
  border-radius: var(--radius);
  background: var(--surface);
  line-height: 1.65;
  font-size: var(--text-body, 0.9375rem);
  max-width: 92%;
}
.bubble.user {
  align-self: flex-end;
  background: var(--brand-primary-light);
}
.bubble.assistant {
  align-self: flex-start;
  margin-right: 6%;
}
.bubble small {
  color: var(--muted);
  display: block;
  margin-bottom: var(--sp-1, 0.25rem);
}
.bubble-text {
  margin: 0;
  overflow-wrap: anywhere;
}
.output-warning {
  margin: 0 0 var(--sp-1, 0.25rem);
  color: var(--st-suspend-text);
  font-size: var(--text-meta);
}
.pause-card {
  border: 1px solid color-mix(in srgb, var(--st-suspend) 45%, transparent);
  background: color-mix(in srgb, var(--st-suspend) 10%, var(--surface));
  border-radius: var(--radius);
  padding: var(--sp-3, 0.75rem);
  display: grid;
  gap: var(--sp-2, 0.5rem);
}
.pause-card p {
  margin: 0;
}
.run-strip {
  display: flex;
  align-items: center;
  gap: var(--sp-3, 0.75rem);
  flex-wrap: wrap;
  font-size: var(--text-meta);
}
.run-strip .strip-actions {
  margin-left: auto;
  display: inline-flex;
  gap: var(--sp-2, 0.5rem);
}
.strip-icon {
  width: 1em;
  height: 1em;
  vertical-align: -0.15em;
  margin-right: 4px;
}
.advanced :deep(.el-collapse-item__content) {
  display: grid;
  gap: var(--sp-3, 0.75rem);
}
/* U11 事件流（T-U11 #8）：气泡行/tool 行/生命周期灰条 + 原始 JSON 行级展开。
   动效走 --motion-* token（reduced-motion 全局开关兜底）。 */
.event-stream {
  display: flex;
  flex-direction: column;
  gap: var(--sp-2, 0.5rem);
  max-height: 26rem;
  overflow-y: auto;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  padding: var(--sp-2, 0.5rem);
}
.event-bubble {
  max-width: 92%;
}
.event-bubble .bubble-text {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  margin: 0;
}
.event-tool {
  display: grid;
  gap: var(--sp-1, 0.25rem);
}
.event-lifecycle {
  display: flex;
  align-items: baseline;
  gap: var(--sp-2, 0.5rem);
  flex-wrap: wrap;
  background: var(--surface);
  color: var(--muted);
  border-radius: var(--radius);
  padding: 2px var(--sp-2, 0.5rem);
  font-size: var(--text-meta, 13px);
}
.event-dot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: currentColor;
  flex: none;
  align-self: center;
}
.event-life-label {
  color: var(--ink);
  font-weight: 600;
}
.event-life-summary {
  overflow-wrap: anywhere;
}
.event-life-type {
  margin-left: auto;
  font-size: var(--text-meta, 13px);
  opacity: 0.75;
}
.event-raw {
  margin-top: var(--sp-1, 0.25rem);
}
.event-raw summary {
  cursor: pointer;
  color: var(--muted);
  font-size: var(--text-meta, 13px);
  width: fit-content;
}
.event-raw pre {
  margin: var(--sp-1, 0.25rem) 0 0;
  background: var(--bg);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  padding: var(--sp-2, 0.5rem);
  max-height: 16rem;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: var(--text-meta, 13px);
}
.paused-table {
  margin: var(--sp-2, 0.5rem) 0;
}
.paused-key,
.paused-value {
  overflow-wrap: anywhere;
  font-size: var(--text-meta, 13px);
}
.badge.step {
  padding: 0 var(--sp-2, 0.5rem);
  border-radius: 999px;
  font-size: var(--text-meta);
  color: var(--st-suspend-text);
  background: color-mix(in srgb, var(--st-suspend) 15%, transparent);
}
.chat-bar {
  display: flex;
  align-items: flex-end;
  gap: var(--sp-3, 0.75rem);
}
.chat-bar .el-input {
  flex: 1;
  min-width: 0;
}
.chat-bar .badge {
  flex-shrink: 0;
}
</style>
