<script setup lang="ts">
/** U12 内置构建助手入口（管理台右下角悬浮按钮 + 轻量面板）。
 *
 * - 可见性：agent.build 能力或 BUILDER/EDITOR/ADMIN 角色（build-assistant.ts 纯函数，
 *   AppShell 传当前身份）；可见性不是授权，服务端按应用 guard.roles 逐请求复核。
 * - 会话绑定当前主体：当前登录票据创建会话；写动作产生的审批进入该主体租户确认中心
 *   （/approvals），发起人 ≠ 确认人由服务端角色门保证，面板只提示不代办确认。
 * - 零业务定制代码：仅调用既有会话 API（POST sessions / turns、GET events）。
 */
import { computed, nextTick, onUnmounted, ref, watch } from "vue";
import { useApi, useAuth } from "../../shared/api";
import {
  ASSISTANT_APP_CODE,
  assistantEntryVisible,
  foldAssistantEvents,
  turnRequest,
  turnSettled,
  type AssistantEvent,
} from "./build-assistant";

const auth = useAuth();
// U12：api 客户端按调用创建（面板随主应用常驻，捕获的会话作用域会因登录/重登过期）。

const visible = computed(() =>
  assistantEntryVisible({ roles: auth.roles, capabilities: auth.user?.capabilities ?? null }),
);

const open = ref(false);
const busy = ref(false);
const hint = ref("");
const error = ref("");
const input = ref("");
const sessionId = ref("");
const events = ref<AssistantEvent[]>([]);
const turn = ref(0);
const listRef = ref<HTMLElement | null>(null);
let pollTimer: number | undefined;

interface Bubble {
  role: "user" | "assistant";
  text: string;
  tools?: string[];
  approval?: boolean;
  error?: boolean;
}
const bubbles = ref<Bubble[]>([]);

const view = computed(() => foldAssistantEvents(events.value));
const pendingApproval = computed(() => view.value.pendingApproval);
const toolSummary = computed(() =>
  view.value.toolCalls.length ? `本轮工具调用：${view.value.toolCalls.map((t) => t.name).join("、")}` : "",
);

watch(open, (value) => {
  if (value && !sessionId.value) void openSession();
});
watch(pendingApproval, (value) => {
  if (!value && bubbles.value.some((b) => b.approval)) {
    // 审批已在确认中心处置：提示用户回看结果（轮次续跑由引擎完成）。
    bubbles.value = bubbles.value.map((b) => (b.approval ? { ...b, approval: false } : b));
  }
});

async function openSession() {
  error.value = "";
  try {
    const session = await useApi()<any>(`/v1/apps/${ASSISTANT_APP_CODE}/sessions`, "POST", {});
    sessionId.value = String(session.sessionId ?? "");
    events.value = [];
    bubbles.value = [
      {
        role: "assistant",
        text: "你好，我是内置构建助手。可以问我：怎么把业务 API 接入成技能、应用怎么编排发布、预检为什么没过、待办确认有多少；也可以让我代办建草稿/发起预检/连接测试（写动作需有权确认人在确认中心批准）。",
      },
    ];
  } catch (e: any) {
    hint.value =
      e?.status === 404 || e?.status === 409
        ? "构建助手未安装：请先运行 scripts/seed-build-assistant.mjs 登记内置资产"
        : e?.message || "助手会话创建失败，请稍后重试";
  }
}

async function send() {
  const text = input.value.trim();
  if (!text || busy.value) return;
  error.value = "";
  let request: { requestId: string; inputs: { message: string } };
  try {
    request = turnRequest(text);
  } catch (e: any) {
    error.value = e?.message ?? "输入无效";
    return;
  }
  if (!sessionId.value) await openSession();
  if (!sessionId.value) return;
  input.value = "";
  bubbles.value.push({ role: "user", text });
  busy.value = true;
  turn.value += 1;
  const currentTurn = turn.value;
  await nextTick();
  listRef.value?.scrollTo({ top: listRef.value.scrollHeight });
  try {
    const result = await useApi()<any>(
      `/v1/apps/${ASSISTANT_APP_CODE}/sessions/${encodeURIComponent(sessionId.value)}/turns`,
      "POST",
      request,
    );
    const from = events.value.length ? Math.max(...events.value.map((e) => e.seq ?? 0)) : 0;
    await pollUntilSettled(from, currentTurn, text, String(result?.runId ?? ""));
  } catch (e: any) {
    error.value = e?.message || "发送失败，请稍后重试";
  } finally {
    busy.value = false;
    await nextTick();
    listRef.value?.scrollTo({ top: listRef.value.scrollHeight });
  }
}

async function pollUntilSettled(afterSeq: number, currentTurn: number, question: string, runId: string) {
  const deadline = Date.now() + 120_000;
  let cursor = afterSeq;
  while (Date.now() < deadline) {
    await new Promise((r) => setTimeout(r, 1200));
    const batch = await useApi()<any>(
      `/v1/apps/${ASSISTANT_APP_CODE}/sessions/${encodeURIComponent(sessionId.value)}/events?afterSeq=${cursor}&limit=200`,
      "GET",
    );
    const list = Array.isArray(batch?.events) ? batch.events : [];
    for (const item of list) {
      events.value.push(item as AssistantEvent);
      cursor = Math.max(cursor, Number(item?.seq ?? cursor));
    }
    const folded = foldAssistantEvents(events.value);
    // dev-hmac 会话事件流无 assistant/turn-end 事件：助手回复以运行输出为准（run.output.text）。
    if (runId) {
      try {
        const run = await useApi()<any>(`/admin/runs/${encodeURIComponent(runId)}`, "GET");
        const status = String(run?.status ?? "");
        const text = String(run?.output?.text ?? "");
        if (text && status !== "RUNNING") folded.reply = text;
        if (["SUCCEEDED", "FAILED", "CANCELLED"].includes(status)) {
          syncBubbles(folded, question, currentTurn);
          return;
        }
        if (status === "WAITING_APPROVAL") folded.pendingApproval = folded.pendingApproval ?? { callId: "", roles: [] };
      } catch {
        // 运行视图读取失败按事件流继续等待
      }
    }
    syncBubbles(folded, question, currentTurn);
    if (turnSettled(events.value)) return;
  }
  error.value = "本轮等待超时，稍后可在运行监控查看结果";
}

function syncBubbles(
  folded: ReturnType<typeof foldAssistantEvents>,
  question: string,
  currentTurn: number,
) {
  const next = bubbles.value.filter((b) => b.role === "user" || (b as any).turn !== currentTurn);
  const tail: Bubble[] = [];
  if (folded.reply) tail.push({ role: "assistant", text: folded.reply, turn: currentTurn } as Bubble);
  if (folded.toolCalls.length)
    tail.push({
      role: "assistant",
      text: `已调用平台只读/功能工具：${folded.toolCalls.map((t) => t.name).join("、")}（来源标注见回复）`,
      tools: folded.toolCalls.map((t) => t.name),
      turn: currentTurn,
    } as Bubble);
  if (folded.pendingApproval)
    tail.push({
      role: "assistant",
      text: "写动作已发起，等待有权确认人在确认中心批准（发起人≠确认人；同一主体自批会被拒绝）。批准后草稿才会真实创建。",
      approval: true,
      turn: currentTurn,
    } as Bubble);
  if (folded.error) tail.push({ role: "assistant", text: folded.error, error: true, turn: currentTurn } as Bubble);
  bubbles.value = [...next, ...tail];
  void question;
}

function toggle() {
  open.value = !open.value;
}

onUnmounted(() => {
  if (pollTimer !== undefined) window.clearInterval(pollTimer);
});
</script>

<template>
  <template v-if="visible">
    <button
      v-if="!open"
      type="button"
      class="assistant-fab"
      data-testid="build-assistant-entry"
      title="构建助手"
      aria-label="打开构建助手"
      @click="toggle"
    >
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true">
        <rect x="4" y="6" width="16" height="12" rx="3" />
        <path d="M9 11h.01M15 11h.01M9 15h6" stroke-linecap="round" />
        <path d="M12 3v3" stroke-linecap="round" />
      </svg>
      <span>构建助手</span>
    </button>
    <section v-else class="assistant-panel" data-testid="build-assistant-panel" aria-label="构建助手对话面板">
      <header class="assistant-head">
        <strong>构建助手</strong>
        <small class="muted">平台内置 · ap-build-assistant · 会话绑定当前主体</small>
        <button type="button" class="assistant-close" aria-label="收起构建助手" @click="toggle">收起</button>
      </header>
      <div v-if="hint" class="assistant-hint">{{ hint }}</div>
      <div ref="listRef" class="assistant-turns" role="log" aria-live="polite">
        <div v-for="(bubble, index) in bubbles" :key="index" :class="['assistant-bubble', bubble.role, { error: bubble.error }]">
          <p>{{ bubble.text }}</p>
          <ul v-if="bubble.tools?.length" class="assistant-tools">
            <li v-for="name in bubble.tools" :key="name"><code>{{ name }}</code></li>
          </ul>
        </div>
        <div v-if="pendingApproval" class="assistant-approval" data-testid="assistant-approval-hint">
          <p>写动作待确认：请在「确认中心」由有权确认人处置（发起人≠确认人）。</p>
          <a href="#/approvals">打开确认中心 →</a>
        </div>
        <div v-if="toolSummary && !pendingApproval" class="assistant-meta">{{ toolSummary }}</div>
      </div>
      <p v-if="error" class="assistant-error">{{ error }}</p>
      <footer class="assistant-input">
        <input
          v-model="input"
          type="text"
          placeholder="例如：我想把业务 API 接进来怎么起步"
          aria-label="向构建助手提问"
          :disabled="busy"
          @keydown.enter="send"
        />
        <button type="button" :disabled="busy || !input.trim()" @click="send">
          {{ busy ? "思考中…" : "发送" }}
        </button>
      </footer>
    </section>
  </template>
</template>

<style scoped>
.assistant-fab {
  position: fixed;
  right: var(--sp-5);
  bottom: var(--sp-5);
  z-index: 40;
  display: inline-flex;
  align-items: center;
  gap: var(--sp-2);
  padding: var(--sp-3) var(--sp-4);
  border: 1px solid var(--border-strong);
  border-radius: 999px;
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: var(--text-body);
  cursor: pointer;
  box-shadow: var(--shadow-2);
}
.assistant-fab:hover {
  border-color: var(--accent);
  color: var(--accent);
}
.assistant-fab svg {
  width: 1.1rem;
  height: 1.1rem;
}
.assistant-panel {
  position: fixed;
  right: var(--sp-5);
  bottom: var(--sp-5);
  z-index: 40;
  display: flex;
  flex-direction: column;
  width: min(26rem, calc(100vw - 2 * var(--sp-5)));
  max-height: min(70vh, 42rem);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius);
  background: var(--bg-surface);
  box-shadow: var(--shadow-2);
}
.assistant-head {
  display: flex;
  align-items: baseline;
  gap: var(--sp-2);
  padding: var(--sp-3) var(--sp-4);
  border-bottom: 1px solid var(--border-subtle);
}
.assistant-head small {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.assistant-close {
  border: 0;
  background: none;
  color: var(--muted);
  cursor: pointer;
  font-size: var(--text-meta);
}
.assistant-close:hover {
  color: var(--text-primary);
}
.assistant-hint,
.assistant-error {
  margin: 0;
  padding: var(--sp-2) var(--sp-4);
  font-size: var(--text-meta);
  color: var(--st-fail);
}
.assistant-hint {
  color: var(--muted);
}
.assistant-turns {
  display: grid;
  gap: var(--sp-2);
  padding: var(--sp-3) var(--sp-4);
  overflow-y: auto;
  min-height: 8rem;
}
.assistant-bubble {
  max-width: 92%;
  padding: var(--sp-2) var(--sp-3);
  border-radius: var(--radius);
  font-size: var(--text-body);
  white-space: pre-wrap;
  word-break: break-word;
}
.assistant-bubble.user {
  justify-self: end;
  background: var(--accent-subtle);
}
.assistant-bubble.assistant {
  justify-self: start;
  background: var(--bg-surface-2);
}
.assistant-bubble.error {
  color: var(--st-fail);
}
.assistant-bubble p {
  margin: 0;
}
.assistant-tools {
  margin: var(--sp-1) 0 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-1);
}
.assistant-tools code {
  font-size: var(--text-meta);
  padding: 0 var(--sp-1);
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  border-radius: 4px;
}
.assistant-approval {
  justify-self: stretch;
  padding: var(--sp-2) var(--sp-3);
  border: 1px dashed var(--accent);
  border-radius: var(--radius);
  font-size: var(--text-meta);
}
.assistant-approval p {
  margin: 0 0 var(--sp-1);
}
.assistant-meta {
  font-size: var(--text-meta);
  color: var(--muted);
}
.assistant-input {
  display: flex;
  gap: var(--sp-2);
  padding: var(--sp-3) var(--sp-4);
  border-top: 1px solid var(--border-subtle);
}
.assistant-input input {
  flex: 1;
  min-width: 0;
  padding: var(--sp-2) var(--sp-3);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius);
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: var(--text-body);
}
</style>
