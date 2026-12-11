<script setup lang="ts">
/**
 * F4-2 执行请求（用户发起唯一入口；M5-2 切真实 API）：输入区[本次任务模式 Plan 规划|Agent 执行]
 * （默认 AGENT）→POST /v1/apps/{code}/tasks(requestId/mode/goal/inputs/sessionId/sessionCursor)
 * →消息流任务卡（TaskCard 轮询 GET /v1/tasks/{id}/events 游标增量）→终态「带回会话草稿重新提交」
 * 回填输入区。PLAN 路径：任务到 PLAN_READY 出计划卡→PlanCard 确认→执行（shared/api-plan 真实端点）。
 * 真实模式下任务推进由服务端事件驱动（前端轮询详情/事件增量；阶段二可切 SSE）。
 */
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { guard, submitTask, taskDetail, type TaskRow } from "../../shared/api-task";
import { demoFlowEnabled, demoFlowFor, nextKey, type FlowMessage, type SessionView } from "./demo-flow";
import ToolCallCard from "./cards/ToolCallCard.vue";
import PlanCard from "./cards/PlanCard.vue";
import TaskCard from "./cards/TaskCard.vue";

import { publicAnswerText } from "../../shared/public-answer";
import AssistantAnswer from "../../shared/components/AssistantAnswer.vue";
import { useApi, useAuth } from "../../shared/api";

type TaskDetail = TaskRow;

const props = defineProps<{ appCode: string; session: SessionView | null; diagnostics?: boolean }>();
const emit = defineEmits<{
  "save-memory": [text: string]
  "session-created": [sessionId: string, title: string]
  "return-session": [sessionId: string]
}>();

// U11（T-U11 #10）：demo 消息流默认关闭（默认真实 API）；仅 ?demo=1 / VITE_DEMO_MODE=1
// 启用，启用时页头挂「演示数据」徽标。
const demo = demoFlowEnabled();

const mode = ref<"PLAN" | "AGENT">("AGENT");

// U17（台账 v1.204 批次）：会话用量小计——TaskCard 上报的模型用量按任务累计。
const taskUsage = ref(new Map<string, { inputTokens: number; outputTokens: number }>());
function onTaskUsage(taskId: string, usage: { inputTokens: number; outputTokens: number } | null) {
  // 切换会话时，旧任务的最后一次轮询可能仍在返回。
  if (!messages.value.some(m => m.kind === "task" && m.taskId === taskId)) return;
  if (usage) taskUsage.value.set(taskId, usage);
  else taskUsage.value.delete(taskId);
}
const sessionUsageLabel = computed(() => {
  let input = 0;
  let output = 0;
  for (const u of taskUsage.value.values()) {
    input += u.inputTokens;
    output += u.outputTokens;
  }
  return output > 0 ? `本次会话 ↑${input} tk · ↓${output} tk · ${taskUsage.value.size} 轮` : "";
});
const draft = ref("");
const goalComposer = ref<{focus():void}>();
function editGoal(text:string) { draft.value=publicAnswerText(text); goalComposer.value?.focus(); }
const busy = ref(false);
const error = ref("");
const messages = ref<FlowMessage[]>([]);
/** sessionCursor：本次会话已提交轮次位置（本地计数；随请求提交给受理端点）。 */
const historyRows = ref<{taskId:string; goal:string}[]>([]);
const showHistory = ref(false);
const historyError = ref("");
const historyBusy = ref(false);
const auth = useAuth();
async function readHistory() {
  if (historyBusy.value) return;
  historyBusy.value = true;
  historyError.value = "";
  try {
    const principal = auth.user?.principalId ?? auth.user?.id;
    if (!principal) throw Error();
    const query = new URLSearchParams({appCode:props.appCode, principalId:String(principal), page:"1", pageSize:"50"});
    const page = await useApi()("/v1/tasks?" + query);
    historyRows.value = (Array.isArray(page?.tasks) ? page.tasks : []).filter((t:any) =>
      String(t.principalId ?? t.principal_id) === String(principal) && (t.appCode ?? t.app_code) === props.appCode)
      .map((t:any) => ({taskId:String(t.taskId ?? t.publicId), goal:publicAnswerText(String(t.goal ?? "")) || "查看任务结果"}));
  } catch { historyError.value = "暂时无法读取任务列表。"; }
  finally { historyBusy.value = false; }
}
function openHistoryTask(taskId: string) {
  messages.value = [{key:nextKey("k"), kind:"task", taskId}];
  taskUsage.value.clear();
  showHistory.value = false;
  startTaskWatch(taskId);
}
function freshTask() {
  pending = undefined;
  messages.value = [];
  draft.value = "";
  error.value = "";
  taskUsage.value.clear();
  showHistory.value = false;
}
function toggleHistory() {
  showHistory.value = !showHistory.value;
  if (showHistory.value) void readHistory();
}
function onEnter(event: KeyboardEvent) {
  if (event.key !== "Enter" || event.shiftKey || event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  void send();
}

const loadSession = async (next: SessionView | null, prevId: string) => {
  const nextId = next?.sessionId ?? "";
  // 两次“新建会话”都会得到空 ID，但属于不同草稿。
  if (nextId && nextId === prevId) return;
  if (!prevId && nextId) {
    // 草稿会话首次发送后定型：保留当前消息流，仅推进游标。
    return;
  }
  taskUsage.value.clear();
  draft.value = "";
  error.value = "";
  messages.value = demo ? demoFlowFor(nextId) : [];
  // 真实数据面：恢复会话消息流中的任务卡——读任务详情决定是否出计划卡/继续观察推进。
  for (const m of messages.value) {
    if (m.kind !== "task" && m.kind !== "plan") continue;
    try {
      const detail = await taskDetail(m.taskId);
      if (!detail) continue;
      if (detail.plan) {
        if (!messages.value.some((msg) => msg.kind === "plan" && msg.taskId === m.taskId))
          messages.value.push({ key: nextKey("p"), kind: "plan", taskId: m.taskId });
      } else if (detail.state !== "PLAN_READY" && !terminalOf(detail.state)) {
        startTaskWatch(m.taskId);
      }
    } catch {
      /* 会话示意消息里的历史任务不可达时如实保留任务卡（详情空态）。 */
    }
  }
};
watch(() => props.session, (next, prev) => { if (demo) void loadSession(next, prev?.sessionId ?? ""); }, { flush: "post" });
void loadSession(props.session, "__init__");

const terminalOf = (state: TaskDetail["state"]) =>
  state === "SUCCEEDED" || state === "FAILED" || state === "CANCELLED";

/** 观察任务推进（真实端点轮询）：PLAN_READY 出计划卡（确认/执行入口）；终态停止。 */
const advancing = new Map<string, ReturnType<typeof setInterval>>();
onBeforeUnmount(() => {
  for (const timer of advancing.values()) clearInterval(timer);
  advancing.clear();
});
function startTaskWatch(taskId: string) {
  if (advancing.has(taskId)) return;
  const observed = messages.value;
  const timer = setInterval(async () => {
    let state: string | undefined;
    try {
      const detail = await taskDetail(taskId);
      if (observed !== messages.value) { clearInterval(timer); advancing.delete(taskId); return; }
      state = detail?.state;
      if (state === "PLAN_READY" && detail?.plan &&
        !messages.value.some((m) => m.kind === "plan" && m.taskId === taskId)) {
        // PLAN 路径（前端稿 §5.4）：计划就绪即在消息流出计划卡（确认/执行入口）。
        messages.value.push({ key: nextKey("p"), kind: "plan", taskId });
      }
    } catch {
      state = undefined;
    }
    if (!state || state === "PLAN_READY" || terminalOf(state as TaskDetail["state"])) {
      clearInterval(timer);
      advancing.delete(taskId);
    }
  }, 1500);
  advancing.set(taskId, timer);
}

let pending: {goal:string; mode:string; requestId:string; originSessionId?:string} | undefined;
async function send() {
  const goal = draft.value.trim();
  if (!goal || busy.value) return;
  const submittedFlow = messages.value;
  const selectedMode = mode.value;
  if (!pending || pending.goal !== goal || pending.mode !== selectedMode)
    pending = {goal, mode:selectedMode, requestId: crypto.randomUUID(), originSessionId:props.session?.sessionId || undefined};
  const {requestId, originSessionId} = pending;
  busy.value = true;
  error.value = "";
  try {
    // 走查 10 号复走实测（§5 ③S6）：任务提交不带 sessionId/sessionCursor——engine 的 direct
    // 派单分支要求会话字段为空（Tasks L224-226），带会话的任务无驱动方、永久停在 ACCEPTED。
    // 会话上下文属「会话对话」面（PortalConversation 轮次）；「执行任务」面的任务一律直发。
    const res = await guard(() =>
      submitTask({
        appCode: props.appCode,
        requestId,
        originSessionId,
        mode: mode.value,
        goal,
        inputs: { message: goal },
      }),
    );
    if (messages.value !== submittedFlow) return;
    if ("error" in res) {
      error.value = publicAnswerText(res.userMessage) || '任务提交失败，请稍后核对任务列表。';
      return;
    }
    pending = undefined;
    messages.value.push({ key: nextKey("u"), kind: "text", role: "user", text: goal });
    messages.value.push({ key: nextKey("k"), kind: "task", taskId: res.taskId });
    draft.value = "";
    startTaskWatch(res.taskId);
  } catch (e: any) {
    if (messages.value === submittedFlow) error.value = "暂时无法确认提交结果，请核对任务记录。";
  } finally {
    busy.value = false;
  }
}

/** PLAN 执行受理：执行任务由服务端 execute 创建——直接追加任务卡并观察推进。 */
function onExecuted(executionTaskId: string, _sourceTaskId: string) {
  messages.value.push({ key: nextKey("k"), kind: "task", taskId: executionTaskId });
  startTaskWatch(executionTaskId);
}

/** 终态「带回会话草稿重新提交」：原目标回填输入区，模式随原任务。 */
function onReissue(task: TaskDetail) {
  draft.value = task.goal;
  mode.value = task.mode;
  error.value = "";
}
async function returnToChat(taskId: string, id: string) {
  const scope = auth.snapshot(), app = props.appCode;
  try {
    const task = await taskDetail(taskId);
    if (!scope.current()) return;
    if (task?.appCode !== app || task.originSessionId !== id) {
      error.value = "当前身份暂时无法打开原对话。";
      return;
    }
    const result = await useApi()("/v1/apps/" + encodeURIComponent(app) + "/sessions/" + encodeURIComponent(id));
    if (scope.current() && result?.appCode === app && result?.sessionId === id)
      emit("return-session",id);
  } catch {
    if (scope.current()) error.value = "当前身份暂时无法打开原对话。";
  }
}
</script>
<template>
  <div class="assistant-chat">
    <header class="chat-head">
      <span class="chat-title">{{ diagnostics ? "任务用量诊断" : "执行任务" }}</span>
      <el-button text :disabled="busy" @click="freshTask">新建任务</el-button>
      <el-button text :disabled="busy" @click="toggleHistory">{{ showHistory ? "返回任务" : "查看我的任务" }}</el-button>
      <span v-if="demo" class="demo-badge" data-testid="demo-badge" title="当前展示演示消息流（?demo=1 或构建期演示开关启用）；默认走真实 API。">演示数据</span>
    </header>
    <div v-if="showHistory" class="flow task-history">
      <p v-if="historyBusy">正在读取任务…</p>
      <p v-else-if="historyError">{{ historyError }} <el-button @click="readHistory">重试</el-button></p>
      <p v-else-if="!historyRows.length">暂无本人任务。</p>
      <button v-for="task in historyRows" :key="task.taskId" type="button" @click="openHistoryTask(task.taskId)">{{ task.goal }}</button>
    </div>
    <div v-else class="flow">
      <p v-if="!messages.length" class="muted flow-hint">
        任务独立于对话。输入目标直接执行，或先生成计划再确认。
      </p>
      <template v-for="m in messages" :key="m.key">
        <article v-if="m.kind === 'text'" :class="['bubble', m.role]">
          <small class="muted">{{ m.role === "user" ? "你" : "智能体" }}</small>
          <p v-if="m.role === 'user'" class="bubble-text">{{ publicAnswerText(m.text) }}</p>
          <AssistantAnswer v-else :text="m.text" />
          <button v-if="m.role === 'user'" type="button" :disabled="busy" @click="editGoal(m.text)">编辑提问</button>
          <span v-if="m.role === 'assistant'" class="msg-ops">
            <el-button size="small" link type="primary" @click="emit('save-memory', publicAnswerText(m.text))">
              保存为记忆
            </el-button>
          </span>
        </article>
        <ToolCallCard v-else-if="m.kind === 'tool'" :view="m.view" />
        <PlanCard v-else-if="m.kind === 'plan'" :task-id="m.taskId" @executed="onExecuted" />
        <TaskCard v-else :diagnostics="diagnostics" :task-id="m.taskId" @reissue="onReissue" @return-session="id => returnToChat(m.taskId,id)" @usage="onTaskUsage(m.taskId, $event)" />
      </template>
      <p v-if="diagnostics && sessionUsageLabel" class="session-usage muted" role="status">{{ sessionUsageLabel }}</p>
    </div>
    <div class="composer">
      <el-alert
        v-if="error"
        class="composer-error"
        :title="error"
        type="error"
        show-icon
        @close="error = ''"
      />
      <el-input
        ref="goalComposer"
        v-model="draft"
        type="textarea"
        :rows="3"
        placeholder="描述本次目标（执行请求）…"
        @keydown="onEnter"
      />
      <div class="composer-bar">
        <el-radio-group v-model="mode" size="small" aria-label="本次任务模式">
          <el-radio-button value="PLAN">Plan 规划</el-radio-button>
          <el-radio-button value="AGENT">Agent 执行</el-radio-button>
        </el-radio-group>
        <el-button type="primary" :disabled="!draft.trim() || busy" @click="send">发送</el-button>
      </div>
    </div>
  </div>
</template>
<style scoped>
.assistant-chat {
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  padding: var(--sp-4);
  gap: var(--sp-3);
}
.chat-head {
  display: flex;
  align-items: baseline;
  gap: var(--sp-3);
  flex-wrap: wrap;
}
.chat-title {
  font-weight: 600;
}
.chat-session {
  font-size: var(--text-meta);
}
/* U11：演示徽标（demo 路径启用时显示；warning 语义色，不与可用状态混同）。 */
.demo-badge {
  flex: none;
  padding: 0 var(--sp-2, 0.5rem);
  border-radius: 999px;
  font-size: var(--text-meta, 13px);
  color: var(--st-suspend-text);
  background: color-mix(in srgb, var(--st-suspend) 15%, transparent);
  border: 1px solid color-mix(in srgb, var(--st-suspend) 45%, transparent);
}
.flow {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}
.flow-hint {
  margin: 0;
}
.bubble {
  padding: var(--sp-3) var(--sp-4);
  margin: var(--sp-3) 0;
  border-radius: 0.75rem;
  background: var(--surface);
  line-height: 1.65;
  font-size: var(--text-body);
  max-width: 100%;
}
.bubble.user {
  margin-left: 15%;
  background: var(--brand-primary-light);
}
.bubble.assistant {
  margin-right: 15%;
}
.bubble small {
  display: block;
}
.bubble-text {
  margin: var(--sp-1) 0 0;
  white-space: pre-wrap;
}
.msg-ops {
  display: inline-flex;
  margin-top: var(--sp-1);
}
.composer {
  flex-shrink: 0;
  display: grid;
  gap: var(--sp-2);
}
.composer-error {
  margin: 0;
}
.composer-bar {
  display: flex;
  align-items: center;
  gap: var(--sp-3);
}
.cursor-hint {
  font-size: var(--text-meta);
}
.composer-bar .el-button {
  margin-left: auto;
}
.task-history { display: flex; flex-direction: column; align-items: stretch; gap: 6px; }
.task-history button { padding: .7rem; text-align: start; border: 1px solid var(--line); border-radius: 6px; background: var(--surface); color: var(--ink); cursor: pointer; }
</style>
