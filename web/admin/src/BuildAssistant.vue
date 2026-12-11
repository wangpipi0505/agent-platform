<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from "vue";
import SessionVersionNotice from "../../shared/components/SessionVersionNotice.vue";
import HistoricalReplay from "../../shared/components/HistoricalReplay.vue";
import PersonalConfirmationCounts from "../../shared/components/PersonalConfirmationCounts.vue";
import SessionTokenMeter from "../../shared/components/SessionTokenMeter.vue";
import AssistantIcon from "../../shared/components/AssistantIcon.vue";
import AssistantAnswer from "../../shared/components/AssistantAnswer.vue";
import { useApi, useAuth } from "../../shared/api";
import { publicAnswerText } from "../../shared/public-answer";
import { closeFocusedDetails, containAssistantTab, sizeComposer, watchComposer } from "../../shared/assistant-desktop";
import { previousQueryLabel } from "../../shared/previous-query-source";
import { toolReceiptState } from "../../shared/tool-receipt-state";
import { businessAnswer, emptyReplyCompleted, assistantAppCode, assistantEntryVisible, foldAssistantEvents, turnRequest, turnSettled, type AssistantEvent } from "./build-assistant";

const auth = useAuth();
const code = assistantAppCode(import.meta.env.VITE_BUILD_ASSISTANT_APP_CODE);
const visible = computed(() => assistantEntryVisible({ roles: auth.roles, capabilities: auth.user?.capabilities }));
const collection = "/v1/apps/" + encodeURIComponent(code || "") + "/sessions";
type Bubble = { runId?: string; fixedAccount?: boolean; emptyReply?: boolean; previousQuery?: string; role: "assistant" | "user"; text: string; turn: number; sources?: string[]; error?: boolean };
type HistoryRow = { sessionId: string; title: string; lastActiveAt: string };
const fixedVersion = ref<any>();
const open = ref(false), expanded = ref(false), showingHistory = ref(false);
const sending = ref(false), reading = ref(false), accepted = ref(false), pendingApproval = ref(false);
const error = ref(""), input = ref(""), session = ref(""), runId = ref("");
const bubbles = ref<Bubble[]>([]), history = ref<HistoryRow[]>([]), search = ref(""), nextHistory = ref("");
const entry = ref<HTMLButtonElement>(), composer = ref<HTMLTextAreaElement>(), log = ref<HTMLElement>(), panel = ref<HTMLElement>();
const following = ref(true), closeButton = ref<HTMLButtonElement>();
const historyButton = ref<HTMLButtonElement>(), expandButton = ref<HTMLButtonElement>(), searchBox = ref<HTMLInputElement>();
watch(composer,(element,_,onCleanup)=>{ if(element) onCleanup(watchComposer(element)); },{flush:"post"});
watch(input,()=>{ if(composer.value) sizeComposer(composer.value); },{flush:"post"});
let turn = 0, cursor = 0, selection = 0, historySeq = 0, watchRun = 0;
let events: AssistantEvent[] = [];
let eventTurn = 0;
let observation = new AbortController(), historyRead = new AbortController(), sessionRead = new AbortController();
const known = ref<Record<string,string>>({});
const displayNames = computed(() => ({ ...known.value, ...skillNames.value }));
let pending: (ReturnType<typeof turnRequest> & {readOnlyReplayOf?:string}) | undefined;
const skillNames = ref<Record<string,string>>({});
const approvalFields = ref<{label:string;value:string}[]>([]);
async function readApproval(id: number) {
  approvalFields.value = [];
  if (!runId.value) return;
  try {
    const rows = await useApi()<any[]>("/v1/runs/" + encodeURIComponent(runId.value) + "/approvals","GET",undefined,observation.signal);
    if (id !== watchRun) return;
    const row = rows.find(item => item.status === "WAITING_APPROVAL" && item.runId === runId.value);
    const plan = row?.parameterSnapshot?.actionPlan;
    if (!plan) return;
    const labels: Record<string,string> = {applicationNo:"申请号", approvalId:"业务申请号", orderNo:"业务单号", name:"名称", code:"编码", type:"类型"};
    approvalFields.value = Object.entries(labels).flatMap(([key,label]) => {
      const value = plan.diff?.[key];
      return ["string","number"].includes(typeof value) ? [{label,value:publicAnswerText(String(value)).slice(0,128)}] : [];
    });
    if (["HIGH","STANDARD"].includes(plan.risk)) approvalFields.value.push({label:"风险",value:plan.risk === "HIGH" ? "高风险" : "标准"});
  } catch { /* The confirmation center can be opened for the authorized frozen details. */ }
}
const listed = computed(() => history.value.filter(row => row.title && publicAnswerText(row.title).toLocaleLowerCase().includes(search.value.toLocaleLowerCase())));
const busy = computed(() => sending.value || reading.value);
const suggestions = ["查询当前待办", "解释发布前的评测流程"];
function scrollLatest() {
  if (log.value) log.value.scrollTop = log.value.scrollHeight;
  following.value = true;
}
function trackScroll() {
  const el = log.value;
  if (el) following.value = el.scrollHeight - el.scrollTop - el.clientHeight < 40;
}
watch(bubbles, () => { if (following.value) scrollLatest(); }, {flush:"post"});
async function focusInput() { await nextTick(); (code ? composer.value : closeButton.value)?.focus(); }
function reset(keepHistory = false) {
  fixedVersion.value = undefined;
  observation.abort(); historyRead.abort(); sessionRead.abort();
  selection++; historySeq++; watchRun++; session.value = ""; runId.value = ""; turn = 0; cursor = 0; events = []; eventTurn = 0;
  bubbles.value = []; error.value = ""; input.value = ""; pending = undefined;
  accepted.value = false; pendingApproval.value = false; approvalFields.value = []; reading.value = false; sending.value = false;
  if (!keepHistory) { showingHistory.value = false; history.value = []; search.value = ""; nextHistory.value = ""; }
  following.value = true;
}
watch(() => auth.generation, () => { reset(); open.value = false; expanded.value = false; skillNames.value = {}; known.value = {}; }, {flush:"sync"});
onBeforeUnmount(reset);
async function toggle() {
  open.value = !open.value;
  if (!open.value) {
    observation.abort(); historyRead.abort();
    watchRun++; historySeq++; reading.value = false; showingHistory.value = false;
    expanded.value = false;
    await nextTick(); entry.value?.focus(); return;
  }
  await focusInput();
  if (accepted.value && !pendingApproval.value && !sending.value) void observe();
  if (!Object.keys(skillNames.value).length && code) {
    const scope = auth.snapshot();
    try {
      const skills = await useApi()<any[]>("/admin/skills");
      if (scope.current()) skillNames.value = Object.fromEntries(skills.map(row => [row.code, row.name]));
    } catch { /* Only authorized catalog names are shown. */ }
  }
}
function selectSuggestion(text: string) { input.value = text; void focusInput(); }
function newChat() { reset(expanded.value && showingHistory.value); void focusInput(); }
function fail(problem: any, fallback: string) {
  error.value = publicAnswerText(String(problem?.userMessage || problem?.message || fallback));
}
async function loadHistory(more = false) {
  showingHistory.value = true;
  const id = ++historySeq;
  historyRead.abort(); historyRead = new AbortController();
  if (!more) { search.value = ""; history.value = []; nextHistory.value = ""; }
  try {
    const page = await useApi()<any>(collection + "?mine=true&limit=50" + (more ? "&before=" + encodeURIComponent(nextHistory.value) : ""), "GET", undefined, historyRead.signal);
    if (id !== historySeq) return;
    history.value = [...history.value, ...(page.sessions || [])];
    nextHistory.value = page.nextBefore || "";
  } catch (e) { if (id === historySeq) fail(e, "无法读取历史会话"); }
}
function hideHistory() {
  historyRead.abort(); historySeq++; showingHistory.value = false;
}
async function toggleHistory() {
  if (showingHistory.value) { hideHistory(); historyButton.value?.focus(); }
  else {
    void loadHistory();
    await nextTick(); searchBox.value?.focus();
  }
}
function toggleExpanded() {
  expanded.value = !expanded.value;
  if (!expanded.value) hideHistory();
  else if (code && !showingHistory.value) void loadHistory();
  expandButton.value?.focus();
}
function appendEvents(batch: AssistantEvent[], firstTurn = 0) {
  for (const event of batch) {
    if (!event.seq || event.seq <= cursor) continue;
    cursor = event.seq;
    if (event.type === "tool/call" && typeof event.data?.name === "string") known.value[event.data.name] = "业务工具";
    if (event.type === "turn/start") eventTurn = Number(event.data?.turn ?? turn);
    if (eventTurn < firstTurn) continue;
    if (event.type === "turn/start") { events = []; turn = eventTurn; }
    events.push(event);
    if (event.type === "user/message" && !bubbles.value.some(row => row.turn === turn && row.role === "user")) {
      const content = event.data?.content;
      const text = typeof content === "string" ? content : String(content?.message || "");
      bubbles.value.push({role:"user", turn, text});
    }
    if (event.type === "turn/end") project();
  }
}
function project(output?: string, status?: string) {
  const view = foldAssistantEvents(events);
  pendingApproval.value = status === "WAITING_APPROVAL" || !!view.pendingApproval;
  const sources = view.toolCalls.map(call => {
    const result = events.find(e => e.type === "tool/result" && String(e.data?.callId) === call.callId);
    const state = result ? toolReceiptState(result.data ?? {}) : "已请求";
    const time = result?.occurredAt ? new Date(result.occurredAt).toLocaleString() : "";
    return [skillNames.value[call.name] || "业务工具", state, time].filter(Boolean).join(" · ");
  });
  const text = output || view.reply;
  const next = bubbles.value.filter(row => row.turn !== turn || row.role === "user");
  const receipt = events.find(e => e.type === "assistant/message")?.data;
  const emptyReply = !text && !view.error && !pendingApproval.value && emptyReplyCompleted(events, status);
  if (text || sources.length || emptyReply) {
    const previousQuery = !sources.length ? previousQueryLabel(receipt?.previousQueryAt) : undefined;
    next.push({role:"assistant", text, turn, emptyReply, previousQuery, sources,
      fixedAccount:receipt?.confirmationAccountScope === "FIXED_CONNECTION_ACCOUNT",
      runId:typeof receipt?.runId === "string" ? receipt.runId : undefined});
  }
  if (view.error || status === "FAILED" || status === "CANCELLED") next.push({role:"assistant",error:true,turn,text:view.error || "本轮未成功，可在运行详情查看原因"});
  bubbles.value = next;
}
async function restore(row: HistoryRow) {
  if (sending.value) return;
  const sideBySide = expanded.value && showingHistory.value;
  reset(sideBySide);
  const id = selection;
  sessionRead = new AbortController();
  const signal = sessionRead.signal;
  reading.value = true;
  try {
    const path = collection + "/" + encodeURIComponent(row.sessionId);
    const api = useApi();
    const snapshot = await api<any>(path,"GET",undefined,signal);
    if (id !== selection) return;
    fixedVersion.value = snapshot;
    session.value = row.sessionId;
    while (cursor < Number(snapshot.eventWatermark)) {
      const batch = await api<any>(path + "/events?afterSeq=" + cursor + "&limit=200","GET",undefined,signal);
      if (id !== selection) return;
      const before = cursor;
      appendEvents(batch.events || []);
      if (cursor <= before) throw Error("历史消息尚未完整读取，请重新打开会话。");
    }
    const last = snapshot.turns?.at(-1);
    runId.value = last?.run_public_id || "";
    if (last) { accepted.value = !turnSettled(events); project(); }
    if (accepted.value && open.value) void observe();
  } catch (e) { if (id === selection) { reset(); fail(e, "恢复会话失败"); } }
  finally { if (id === selection && !accepted.value) reading.value = false; }
  if (id === selection && open.value && !sideBySide) {
    await nextTick(); log.value?.focus({preventScroll:true});
  }
}
async function observe() {
  if (!session.value || !open.value) return;
  const id = ++watchRun;
  observation.abort(); observation = new AbortController();
  const signal = observation.signal;
  const api = useApi(), path = collection + "/" + encodeURIComponent(session.value);
  const expectedTurn = turn;
  reading.value = true; error.value = "";
  try {
    const deadline = Date.now() + 120000;
    do {
      const result = await api<any>(path + "/events?afterSeq=" + cursor + "&limit=200","GET",undefined,signal);
      if (id !== watchRun) return;
      appendEvents(result.events || [], expectedTurn);
      let run: any;
      if (runId.value) {
        try { run = await api<any>("/admin/runs/" + encodeURIComponent(runId.value),"GET",undefined,signal); }
        catch { /* A principal may only read the session events. */ }
        if (id !== watchRun) return;
      }
      const done = ["SUCCEEDED","FAILED","CANCELLED"].includes(run?.status) || turnSettled(events);
      project(done && typeof run?.output?.text === "string" ? run.output.text : "", run?.status);
      if (done) { pendingApproval.value = false; accepted.value = false; return; }
      if (pendingApproval.value) { await readApproval(id); return; }
      await new Promise(resolve => setTimeout(resolve, 800));
    } while (id === watchRun && Date.now() < deadline);
    if (id === watchRun) error.value = "仍在等待本轮结果，可稍后刷新。";
  } catch (e) { if (id === watchRun) fail(e, "结果读取中断，请刷新原轮次"); }
  finally { if (id === watchRun) reading.value = false; }
}
async function send(replayOf?:string,historicalText?:string) {
  const text=(historicalText ?? input.value).trim();
  if (!code || !text || busy.value || accepted.value) return;
  const id = selection;
  error.value = ""; sending.value = true;
  try {
    if (!pending || pending.inputs.message !== text || pending.readOnlyReplayOf !== replayOf)
      pending = {...turnRequest(text), ...(replayOf ? {readOnlyReplayOf:replayOf} : {})};
    const api = useApi();
    if (!session.value) {
      const created = await api<any>(collection, "POST", {});
      if (selection !== id) return;
      if (!created?.sessionId) throw Error("无法确认会话已创建，请重试。");
      fixedVersion.value = created;
      session.value = created.sessionId;
    }
    const result = await api<any>(collection + "/" + encodeURIComponent(session.value) + "/turns", "POST", pending);
    if (selection !== id) return;
    runId.value = result?.runId || "";
    accepted.value = true; turn++; events = [];
    bubbles.value = [...bubbles.value, { role:"user", turn, text }];
    if (!replayOf) input.value = "";
    pending = undefined; following.value = true;
    if (open.value) void observe();
  } catch (e) { if (selection === id) fail(e, "发送失败，请重试"); }
  finally { if (selection === id) sending.value = false; }
}
function panelKey(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229 || panel.value?.querySelector("dialog[open]")) return;
  if (event.key === "Escape") {
    event.preventDefault(); event.stopPropagation();
    if(closeFocusedDetails(event)) return;
    if (showingHistory.value) void toggleHistory();
    else if (expanded.value) toggleExpanded();
    else void toggle();
  } else if (event.key === "Enter" && !event.shiftKey && !event.ctrlKey && !event.altKey && !event.metaKey && event.target === composer.value) {
    event.preventDefault(); void send();
  } else if (expanded.value && panel.value) containAssistantTab(event,panel.value);
}
</script>
<template>
  <template v-if="visible">
    <button v-if="!open" ref="entry" type="button" class="assistant-fab" data-testid="build-assistant-entry" aria-label="打开构建助手" @click="toggle">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><rect x="4" y="6" width="16" height="12" rx="3"/><path d="M9 11h.01M15 11h.01M9 15h6M12 3v3" stroke-linecap="round"/></svg>构建助手
    </button>
    <section v-else ref="panel" :class="['assistant-panel', {expanded}]" data-testid="build-assistant-panel" :role="expanded?'dialog':'complementary'" :aria-modal="expanded || undefined" aria-label="构建助手对话面板" @keydown="panelKey">
      <header class="assistant-head"><span class="brand-mark" aria-hidden="true"><AssistantIcon name="mark"/></span><strong>构建助手</strong>
        <nav aria-label="对话操作">
          <button type="button" title="新建对话" aria-label="新建对话" :disabled="sending" @click="newChat"><AssistantIcon name="add"/></button>
          <button ref="historyButton" type="button" title="查看历史" aria-label="查看历史" aria-controls="build-assistant-history" :aria-expanded="showingHistory" :disabled="!code || sending" @click="toggleHistory"><AssistantIcon name="history"/></button>
          <button ref="expandButton" type="button" :title="expanded?'还原侧栏':'展开助手'" :aria-label="expanded?'还原侧栏':'展开助手'" :aria-pressed="expanded" @click="toggleExpanded"><AssistantIcon name="expand"/></button>
          <button ref="closeButton" type="button" title="收起构建助手" aria-label="收起构建助手" @click="toggle"><AssistantIcon name="close"/></button>
        </nav>
      </header>
      <div class="desktop-body">
      <aside v-show="showingHistory" id="build-assistant-history" class="history" aria-label="我的历史对话">
        <div class="history-top"><h2>历史对话</h2><button @click="toggleHistory">{{expanded?'收起历史':'返回对话'}}</button></div>
        <input ref="searchBox" v-model="search" type="search" placeholder="搜索已加载的对话" aria-label="搜索历史对话">
        <button v-for="row in listed" :key="row.sessionId" class="history-row" :aria-current="row.sessionId===session || undefined" @click="restore(row)">{{publicAnswerText(row.title)}}</button>
        <p v-if="!listed.length">没有匹配的对话</p><button v-if="nextHistory" @click="loadHistory(true)">载入更多</button>
        <p v-if="error && showingHistory && !expanded" class="assistant-error" role="alert">{{error}}</p>
      </aside>
      <div class="conversation" :inert="showingHistory && !expanded">
        <SessionVersionNotice :fixed="fixedVersion" :visible="open" :disabled="sending" diagnostics @create="newChat" />
        <div ref="log" class="assistant-turns" role="log" aria-live="polite" aria-label="对话记录" tabindex="0" @scroll="trackScroll">
          <section v-if="!bubbles.length" class="welcome"><h3>有什么需要帮忙？</h3><p>你好，我是内置构建助手。可以查询待办，也可以协助你准备应用草稿。</p>
            <button v-for="item in suggestions" :key="item" :disabled="!code" @click="selectSuggestion(item)">{{item}}</button></section>
          <article v-for="(bubble,i) in bubbles" :key="i" :class="['assistant-bubble',bubble.role,{error:bubble.error}]">
            <AssistantAnswer v-if="bubble.role==='assistant' && !bubble.error && (bubble.text || bubble.emptyReply)" :text="businessAnswer(bubble.text, displayNames)"/>
            <p v-else-if="bubble.text">{{publicAnswerText(bubble.text)}}</p>
            <PersonalConfirmationCounts v-if="bubble.fixedAccount" :key="session+'-'+bubble.runId" :explain="!bubble.text.includes('接入账号')" />
            <p v-if="bubble.previousQuery" class="assistant-tools">{{ bubble.previousQuery }}</p>
            <details v-if="bubble.sources?.length" class="assistant-tools"><summary>本轮来源</summary><ul><li v-for="source in bubble.sources" :key="source">{{source}}</li></ul></details>
            <button v-if="bubble.role==='user'" type="button" :disabled="busy || accepted" @click="selectSuggestion(publicAnswerText(bubble.text))">编辑提问</button>
            <HistoricalReplay v-else-if="bubble.runId && bubbles[i-1]?.role==='user'" :session="session" :run="bubble.runId"
              :disabled="busy || accepted" @requery="send(bubble.runId,bubbles[i-1].text)" />
          </article>
          <div v-if="pendingApproval" class="assistant-approval" data-testid="assistant-approval-hint"><strong>操作待确认</strong><p>请另一位有权确认的人员核对本次操作。</p><dl v-if="approvalFields.length"><template v-for="field in approvalFields" :key="field.label"><dt>{{ field.label }}</dt><dd>{{field.value}}</dd></template></dl><a href="#/approvals">打开确认中心</a> <button :disabled="busy" @click="observe">刷新确认结果</button></div>
        </div>
        <button v-if="!following" class="latest" @click="scrollLatest">回到最新</button>
      <p v-if="(error || !code) && (!showingHistory || expanded)" class="assistant-error" role="alert">{{error || "助手配置不可用，请联系管理员。"}}</p>
      <p v-if="accepted && !pendingApproval" class="assistant-status" role="status">本轮已受理，关闭后继续运行。 <button v-if="!busy" @click="observe">刷新结果</button></p>
      <footer class="assistant-input"><div class="composer-box"><textarea ref="composer" v-model="input" rows="1" placeholder="输入问题，或继续追问…" aria-label="向构建助手提问" :disabled="!code" :readonly="busy || accepted"></textarea>
        <div class="composer-actions"><small>Shift + Enter 换行</small><button type="button" :aria-label="pendingApproval?'待确认':busy?'处理中…':'发送'" :disabled="!code || busy || accepted || !input.trim()" @click="send()">
          <span v-if="pendingApproval || busy">{{pendingApproval?'待确认':'处理中…'}}</span>
          <AssistantIcon v-else name="send"/>
        </button></div></div>
        <SessionTokenMeter :app="code || ''" :session="session" :active="sending || (accepted && !pendingApproval)" />
      </footer></div></div>
    </section>
  </template>
</template>
<style scoped>
.assistant-fab,.assistant-panel {color:var(--text-primary);background:var(--surface);box-shadow:var(--shadow-2);font-family:system-ui,"Microsoft YaHei",sans-serif}
.assistant-fab {position:fixed;right:20px;bottom:20px;z-index:40;display:flex;align-items:center;gap:8px;padding:10px 16px;border:1px solid var(--border-strong);border-radius:24px;cursor:pointer}
.assistant-fab svg {width:20px;height:20px}
.assistant-panel {position:fixed;inset:0 0 0 auto;z-index:99;width:min(440px,100vw);box-sizing:border-box;border-left:1px solid var(--border-strong);display:flex;flex-direction:column;min-width:0;font-size:15px;line-height:1.65}
@media(max-width:1199px){.assistant-panel{width:min(384px,100vw)}}
.assistant-panel.expanded{width:100vw}
.desktop-body{position:relative;display:flex;flex:1;min-height:0}
.conversation{display:flex;flex:1;flex-direction:column;min-width:0;min-height:0}
.conversation[inert]{visibility:hidden}
.assistant-head {flex:none;display:flex;align-items:center;gap:9px;padding:0 16px;height:60px;border-bottom:1px solid var(--border-subtle)}
.assistant-head strong {flex:1;min-width:0;font-size:15px;font-weight:650;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.assistant-head nav{display:flex;align-items:center;gap:2px}
.assistant-head .brand-mark{width:31px;height:31px;box-sizing:border-box;flex:none;display:grid;place-items:center;color:var(--brand);background:color-mix(in srgb,var(--brand) 13%,var(--surface));border:1px solid color-mix(in srgb,var(--brand) 22%,transparent);border-radius:10px}
.assistant-panel button {cursor:pointer;color:inherit;font:inherit;border:1px solid var(--border-strong);background:var(--surface);border-radius:8px;padding:4px 9px}
.assistant-panel button:disabled {opacity:.55;cursor:default}
.assistant-head button{display:grid;place-items:center;width:32px;height:32px;padding:0;border:0;color:var(--muted)}
.assistant-head button:is(:hover,:focus-visible){color:var(--text-primary);background:var(--brand-subtle)}
.assistant-turns{overflow:auto;min-height:0;flex:1;display:flex;flex-direction:column;align-items:stretch;gap:24px;padding:20px}
.assistant-turns > *{width:min(100%,760px);margin:0 auto;box-sizing:border-box}
.history{box-sizing:border-box;position:absolute;inset:0;z-index:1;overflow:auto;padding:16px;background:var(--surface)}
.expanded .history{position:static;flex:0 0 224px;border-right:1px solid var(--border-subtle)}
.history-top{display:flex;gap:4px;flex-wrap:wrap;align-items:center;justify-content:space-between;margin-bottom:16px}
.history-top h2{margin:0;font-size:18px}.history input,.history-row{box-sizing:border-box;width:100%}
.assistant-panel .history-row{display:block;margin:6px 0;text-align:left;padding:10px;overflow-wrap:anywhere}
.welcome h3 {margin:0 0 8px;font-size:20px}.welcome p{margin:0 0 12px;color:var(--muted)}.welcome button+button{margin-left:8px}
.assistant-bubble{min-width:0;overflow-wrap:anywhere}.assistant-bubble.user{align-self:flex-end;max-width:82%;width:fit-content;margin-left:auto;margin-right:0;padding:8px 12px;border-radius:12px;background:var(--brand-subtle)}
.expanded .assistant-bubble.user{margin-right:max(0px,calc((100% - 760px)/2))}
.assistant-bubble p {white-space:pre-wrap;margin:0}
.assistant-tools,.assistant-status,.history-row {font-size:13px}.assistant-tools summary{cursor:pointer;color:var(--muted)}.assistant-tools ul{margin:4px 0;padding-left:20px}
.assistant-approval{padding:12px;border:1px solid var(--border-strong);border-radius:8px}.assistant-approval p{margin:4px 0}.assistant-approval dl{display:grid;grid-template-columns:auto 1fr;gap:4px 12px;margin:8px 0}.assistant-approval dd{margin:0;overflow-wrap:anywhere}
.assistant-input{flex:none;display:block;padding:8px 16px 14px;border-top:1px solid var(--border-subtle)}
.expanded .assistant-input{padding-inline:max(16px,calc((100% - 760px)/2))}
.expanded .assistant-bubble.assistant :deep(.assistant-md){font-size:16px}
.assistant-input textarea,.history input{font:inherit;color:inherit;border:1px solid var(--border-strong);background:var(--surface);border-radius:12px;padding:7px 12px}
.composer-box{border:1px solid var(--border-strong);border-radius:15px;padding:8px 10px}.composer-box:focus-within{border-color:var(--brand)}.composer-actions{display:flex;align-items:center;justify-content:space-between}.composer-actions small{font-size:12px;color:var(--muted)}.assistant-input textarea{display:block;width:100%;box-sizing:border-box;border:none;background:transparent;outline:none;padding:3px;min-width:0;min-height:calc(1lh + 6px);resize:none;max-height:min(calc(8lh + 6px),25dvh);overflow-y:auto;line-height:1.5}
.assistant-input button{color:var(--surface);background:var(--brand);font-weight:600;padding:0 8px;min-width:32px;height:32px;display:grid;place-items:center}.assistant-error,.assistant-status{margin:0;padding:6px 16px}.assistant-error,.error{color:var(--st-fail)}.latest{align-self:center}
</style>
