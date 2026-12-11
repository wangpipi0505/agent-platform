<script setup lang="ts">
/**
 * F4-3 任务进度卡：与 F3-1 任务工作台同源（M5-2 切真实 API，shared/api-task）——
 * 状态徽章+目标+步骤/子任务树+事件游标增量（taskEvents nextAfterSeq，不 +1）；
 * 终态出「带回会话草稿重新提交」（F4-2，前端稿 §5.3 终态行）。轮询拉真实端点
 * GET /v1/tasks/{id}/events 与 /v1/tasks/{id}（阶段二可切 SSE 事件流接口）。
 */
import { onBeforeUnmount, onMounted, ref, watch } from "vue";
import { publicAnswerText } from "../../../shared/public-answer";
import AssistantAnswer from "../../../shared/components/AssistantAnswer.vue";
import { outputWarning } from "../../../shared/content";
import { taskDetail, taskEvents, taskResult, type TaskRow, type TaskState } from "../../../shared/api-task";
import {
  formatUsageContext,
  formatUsageSpeed,
  formatUsageText,
  usageOf,
  type UsageProjection,
} from "../../../shared/usage-format";

type TaskDetail = TaskRow;
/** 接口稿 §5.2 详情含 subtasks——有则渲染子任务树，占位"无子任务"。 */
type Subtask = { taskId: string; state: string; role?: string };
const subtasksOf = (task: TaskDetail | null): Subtask[] =>
  ((task as (TaskDetail & { subtasks?: Subtask[] }) | null)?.subtasks ?? []) as Subtask[];

/** U17：任务级模型用量（后端 detail.usage 只读投影；纯函数层 usage-format 为唯一实现）。 */
const usageText = ref("");
const speedText = ref("");
const ctxText = ref("");

const props = defineProps<{ taskId: string; diagnostics?: boolean }>();
const emit = defineEmits<{
  reissue: [task: TaskDetail];
  "return-session": [sessionId: string];
  /** U17：详情含用量汇总时上报（父级做会话小计）。 */
  usage: [usage: UsageProjection | null];
}>();

const detail = ref<TaskDetail | null>(null);
// U17：详情刷新后同步用量条文本（token 主文案+速度折算+上下文占用%；投影缺席时空不显示）。
watch(detail, (task) => {
  const usage = usageOf(task);
  usageText.value = usage ? formatUsageText(usage) : "";
  ctxText.value = usage ? formatUsageContext(usage) : "";
  if (usage && task?.createdAt) {
    // 缺少服务端结束时间时隐藏速度，避免重开旧任务后按浏览时间重复折算。
    speedText.value = formatUsageSpeed(usage, task.createdAt, Date.parse(task.updatedAt ?? ""));
  } else speedText.value = "";
});
const received = ref(0);
const latestEvent = ref("");
const cursor = ref(0);
let timer: ReturnType<typeof setInterval> | null = null;

const STATE_LABEL: Record<TaskState, string> = {
  ACCEPTED: "已受理", PLANNING: "规划中", PLAN_READY: "计划就绪", NEEDS_INPUT: "待补输入",
  WAITING_DEPENDENCIES: "等待依赖", QUEUED: "排队中", RUNNING: "运行中", WAITING_APPROVAL: "待确认",
  WAITING_EXTERNAL: "等待外部", WAITING_RECONCILIATION: "待对账",
  SUCCEEDED: "成功", FAILED: "失败", CANCELLED: "已取消",
};
const stateLabel = (state: TaskState) => STATE_LABEL[state] ?? state;
const stateTone = (state: TaskState) =>
  state === "SUCCEEDED" ? "st-ok"
  : state === "FAILED" || state === "CANCELLED" ? "st-fail"
  : state === "RUNNING" || state === "PLANNING" ? "st-run"
  : "st-wait";
const terminal = (state: TaskState) =>
  state === "SUCCEEDED" || state === "FAILED" || state === "CANCELLED";

const answer = ref("");
const structured = ref("");
const warning = ref("");
const resultState = ref<"loading" | "ready" | "failed">("loading");
async function readResult() {
  resultState.value = "loading";
  try {
    const value = await taskResult(props.taskId);
    warning.value = publicAnswerText(outputWarning(value));
    const text = typeof value === "object" && value !== null && "text" in value ? value.text : value;
    if (typeof text === "string") answer.value = text;
    else if (value != null) structured.value = "~~~json\n" + publicAnswerText(JSON.stringify(value, null, 2)) + "\n~~~";
    resultState.value = "ready";
  } catch {
    resultState.value = "failed";
  }
}

const refreshing = ref(false);
const loadFailed = ref(false);
const unavailable = ref(false);
let mounted = true;
const refresh = async () => {
  if (refreshing.value) return;
  refreshing.value = true;
  try {
    loadFailed.value = false;
    const page = await taskEvents(props.taskId, cursor.value);
    cursor.value = page.nextAfterSeq;
    if (page.events.length) {
      received.value += page.events.length;
      latestEvent.value = page.events.at(-1)?.type ?? latestEvent.value;
    }
    detail.value = await taskDetail(props.taskId);
    if (!mounted) return;
    if (detail.value) {
      emit("usage", usageOf(detail.value));
      if (terminal(detail.value.state)) stopPolling();
      if (detail.value.state === "SUCCEEDED") void readResult();
    }
  } catch (error: any) {
    loadFailed.value = true;
    if (error?.status === 403 || error?.status === 404) {
      unavailable.value = true;
      stopPolling();
    }
  } finally {
    refreshing.value = false;
  }
};
const startPolling = () => {
  stopPolling();
  timer = setInterval(() => void refresh(), 1500);
};
const stopPolling = () => {
  if (timer) {
    clearInterval(timer);
    timer = null;
  }
};
onMounted(async () => {
  await refresh();
  if (mounted && !unavailable.value && (!detail.value || !terminal(detail.value.state))) startPolling();
});
onBeforeUnmount(() => { mounted = false; stopPolling(); });

const reissue = () => {
  if (detail.value) emit("reissue", detail.value);
};
const stepsOf = (task: TaskDetail | null) => task?.steps ?? [];
</script>
<template>
  <section v-if="detail" class="task-card" data-kind="task-card">
    <header class="task-head">
      <span v-if="diagnostics" class="font-mono task-id">{{ detail.taskId }}</span>
      <span :class="['badge', stateTone(detail.state)]">{{ stateLabel(detail.state) }}</span>
      <span class="badge st-wait">{{ detail.mode === "PLAN" ? "Plan 规划" : "Agent 执行" }}</span>
      <span v-if="diagnostics" class="muted font-mono event-cursor">事件 {{ received }}/{{ detail.eventWatermark }} · 游标 {{ cursor }}</span>
    </header>
    <p class="task-goal">{{ publicAnswerText(detail.goal) }}</p>
    <el-button v-if="detail.originSessionId" link @click="emit('return-session',detail.originSessionId)">返回原对话</el-button>
    <section v-if="detail.state === 'SUCCEEDED'" class="task-result" aria-label="任务结果" aria-live="polite">
      <p v-if="resultState === 'loading'">正在读取任务结果…</p>
      <template v-else-if="resultState === 'failed'">
        <p>任务已完成，暂时无法读取结果。重试只读取结果。</p>
        <el-button @click="readResult">重新读取结果</el-button>
      </template>
      <template v-else>
        <p v-if="warning" role="alert">{{ warning }}</p>
        <AssistantAnswer v-if="answer" :text="answer" />
        <AssistantAnswer v-else-if="structured" :text="structured" />
        <p v-else>任务已完成，未返回可展示的结果。</p>
      </template>
    </section>
    <!-- U17：模型用量条（只读投影；缺席=无模型调用不显示）。速度=输出 token/任务时长大致折算；上下文占用%=（入+出）÷窗口。 -->
    <p
      v-if="diagnostics && usageText"
      class="task-usage muted"
      title="口径：模型调用输入/输出 token 合计；上下文占用%=（输入+输出）÷模型上下文窗口；速度按输出 token÷任务时长大致折算（轮询模型，非流式精确值）"
    >
      {{ usageText }}<template v-if="speedText"> · {{ speedText }}</template><template v-if="ctxText"> · {{ ctxText }}</template>
    </p>
    <div v-if="diagnostics" class="task-trees">
      <div class="tree">
        <small class="muted">步骤</small>
        <ul>
          <li v-for="step in stepsOf(detail)" :key="step.stepId" class="tree-row">
            <span :class="['dot', stateTone(step.state as TaskState)]" />
            <span class="font-mono">{{ step.stepId }}</span>
            <span class="muted">{{ step.state }}</span>
            <span v-if="step.resultDigest" class="font-mono digest">{{ step.resultDigest }}</span>
          </li>
          <li v-if="!stepsOf(detail).length" class="muted">暂无步骤</li>
        </ul>
      </div>
      <div class="tree">
        <small class="muted">子任务</small>
        <ul>
          <li v-for="sub in subtasksOf(detail)" :key="sub.taskId" class="tree-row">
            <span class="font-mono">{{ sub.taskId }}</span>
            <span class="muted">{{ sub.role ? `${sub.role} · ` : "" }}{{ sub.state }}</span>
          </li>
          <li v-if="!subtasksOf(detail).length" class="muted">无子任务</li>
        </ul>
      </div>
    </div>
    <p v-if="diagnostics && latestEvent" class="muted latest">最新事件 {{ latestEvent }}</p>
    <div v-if="terminal(detail.state)" class="task-terminal">
      <el-button size="small" type="primary" plain @click="reissue">编辑任务草稿</el-button>
    </div>
  </section>
  <p v-else class="muted card-hint" role="status">{{ unavailable ? "该任务不存在或当前没有读取权限。" : loadFailed ? "暂时无法读取任务，正在重试…" : "正在读取任务…" }}</p>
</template>
<style scoped>
.task-card {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  padding: var(--sp-3);
  margin: var(--sp-2) 0;
  display: grid;
  gap: var(--sp-2);
}
.task-card { grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.task-result pre { overflow: auto; }
.task-head {
  display: flex;
  align-items: center;
  gap: var(--sp-2);
  flex-wrap: wrap;
}
.task-id {
  font-weight: 600;
}
.event-cursor {
  margin-left: auto;
  font-size: var(--text-meta);
}
.badge {
  padding: 0 var(--sp-2);
  border-radius: 999px;
  font-size: var(--text-meta);
}
.st-ok {
  color: var(--st-ok-text);
  background: color-mix(in srgb, var(--st-ok) 18%, transparent);
}
.st-run {
  color: var(--st-run-text);
  background: color-mix(in srgb, var(--st-run) 18%, transparent);
}
.st-wait {
  color: var(--st-wait-text);
  background: color-mix(in srgb, var(--st-wait) 18%, transparent);
}
.st-fail {
  color: var(--st-fail-text);
  background: color-mix(in srgb, var(--st-fail) 18%, transparent);
}
.task-usage {
  margin: 0 0 var(--sp-2);
  font-size: var(--text-meta, 13px);
}
.task-goal {
  margin: 0;
  line-height: 1.6;
}
.task-trees {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: var(--sp-3);
  font-size: var(--text-meta);
}
.tree ul {
  list-style: none;
  margin: var(--sp-1) 0 0;
  padding: 0;
  display: grid;
  gap: var(--sp-1);
}
.tree-row {
  display: flex;
  align-items: center;
  gap: var(--sp-2);
}
.dot {
  width: 0.5rem;
  height: 0.5rem;
  border-radius: 999px;
  display: inline-block;
}
.digest {
  color: var(--nav-muted);
}
.latest {
  margin: 0;
  font-size: var(--text-meta);
}
.task-terminal {
  display: flex;
}
.card-hint {
  margin: var(--sp-2) 0;
}
@media (max-width: 768px) {
  .task-trees {
    grid-template-columns: 1fr;
  }
}
</style>
