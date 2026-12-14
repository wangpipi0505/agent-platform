<script setup lang="ts">
import { promptDraft } from "../assistant.js/src/experience";
import SessionVersionNotice from "./components/SessionVersionNotice.vue";
import HistoricalReplay from "./components/HistoricalReplay.vue";
import PersonalConfirmationCounts from "./components/PersonalConfirmationCounts.vue";
import SessionTokenMeter from "./components/SessionTokenMeter.vue";
import AssistantAnswer from "./components/AssistantAnswer.vue";
import { publicAnswerText } from "./public-answer";
import { previousQueryLabel } from "./previous-query-source";
import ErrorMessage from "./components/ErrorMessage.vue";
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue';
import { combinedSignal, useApi, useAuth } from './api';
import { streamEvents } from '../debug-panel/events';
import { readTranscript, followTranscript, applySourceEvent, portalTurnBody } from './portal-conversation';

const props = withDefaults(defineProps<{ appCode: string; sessionId: string; workspaceReader?: boolean; bindCurrentExperience?: boolean; visible?: boolean; assistantName?: string; welcome?: string; prompts?: {title: string; draft: string}[] }>(), { visible: true, prompts: () => [] });
const emit = defineEmits<{ created: [id: string, title: string]; currentVersion: [] }>();
const fixedVersion = ref<any>();
const displayedName = computed(() => fixedVersion.value
  ? fixedVersion.value.experience?.title || fixedVersion.value.appName || "智能助手" : props.assistantName || "智能助手");
const displayedWelcome = computed(() => fixedVersion.value ? fixedVersion.value.experience?.welcomeText : props.welcome);
const displayedPrompts = computed<{title:string; draft:string}[]>(() => {
  if (!fixedVersion.value) return props.prompts;
  const xp = fixedVersion.value.experience;
  const prompts = (Array.isArray(xp?.prompts) ? xp.prompts : []).filter((p:any) => typeof p?.title === "string")
    .map((p:any) => ({title:p.title,draft:promptDraft(p)}));
  const capabilities = (Array.isArray(xp?.capabilities) ? xp.capabilities : []).filter((p:any) => typeof p?.label === "string")
    .map((p:any) => ({title:p.label,draft:p.label}));
  return [...prompts, ...capabilities].filter((p, i, rows) => rows.findIndex(row => row.title === p.title) === i);
});
const auth = useAuth();
const transcript = ref(readTranscript({ eventWatermark: 0, messages: [] }));
const draft = ref('');
const error = ref('');
const disconnected = ref(false);
const sending = ref(false);
const log = ref<HTMLElement>();
const shell = ref<HTMLElement>(), readerBody = ref<HTMLElement>(), readerClose = ref<HTMLButtonElement>();
const readerTitle = ref("");
let returnFocus: HTMLElement | null = null, returnScroll = 0;
function openReader(title: string, content: HTMLElement) {
  if (!props.workspaceReader || !shell.value || shell.value.clientWidth < 850 || window.innerWidth < 1200) return false;
  returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  returnScroll = log.value?.scrollTop ?? 0;
  readerTitle.value = title;
  void nextTick(() => {
    readerBody.value?.replaceChildren(content);
    readerClose.value?.focus({preventScroll:true});
  });
  return true;
}
function closeReader(restore = true) {
  if (!readerTitle.value) return;
  readerTitle.value = "";
  if (restore) void nextTick(() => {
    if (log.value) log.value.scrollTop = returnScroll;
    if (returnFocus?.isConnected) returnFocus.focus({preventScroll:true});
  });
}
function openSources(event: MouseEvent, sources: string[]) {
  const list = document.createElement("ul");
  for (const source of sources) {
    const row = document.createElement("li");
    row.textContent = source;
    list.append(row);
  }
  if (openReader("本轮来源",list)) event.preventDefault();
}
watch(() => [props.sessionId, props.visible, props.appCode], () => closeReader(false));
const followLatest = ref(true);
const newMessage = ref(false);
const loadingHistory = ref(false);
const composer = ref<{ focus: () => void }>();
const composing = ref(false);
function onEnter(event: KeyboardEvent) {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229 || composing.value) return;
  event.preventDefault();
  void send();
}
function latest() {
  if (log.value) log.value.scrollTop = log.value.scrollHeight;
  followLatest.value = true;
  newMessage.value = false;
}
function usePrompt(text: string) {
  draft.value = text;
  composer.value?.focus();
}
function trackScroll() {
  const el = log.value;
  if (el) followLatest.value = el.scrollHeight - el.scrollTop - el.clientHeight < 48;
  if (followLatest.value) newMessage.value = false;
}
watch(() => transcript.value.messages.at(-1), () => {
  if (followLatest.value) latest();
  else newMessage.value = true;
}, { flush: 'post' });

const activeId = ref('');
let pending: { text: string; id: string; replayOf?: string } | undefined;
let selection = new AbortController();

const collection = () => '/v1/apps/' + encodeURIComponent(props.appCode) + '/sessions';

async function restoreSources(path: string, snapshot: ReturnType<typeof readTranscript>, signal: AbortSignal) {
  const api = useApi();
  let after = 0;
  const mark = Number(snapshot.cursor);
  while (after < mark) {
    const page = await api(path + "/events?surfaceOnly=true&limit=200&afterSeq=" + after, "GET", undefined, signal);
    signal.throwIfAborted();
    for (const event of page.events ?? []) {
      if (event.seq > mark) break;
      applySourceEvent(snapshot, {...event,seq:String(event.seq)});
    }
    if (!Number.isSafeInteger(page.nextAfterSeq) || page.nextAfterSeq <= after) return;
    after = page.nextAfterSeq;
    if (!page.truncated) return;
  }
}
async function observe(id: string, signal: AbortSignal) {
  const api = useApi();
  const path = collection() + '/' + encodeURIComponent(id);
  try {
    loadingHistory.value = true;
    const snapshot = await api(path, 'GET', undefined, signal);
    signal.throwIfAborted();
    fixedVersion.value = snapshot;
    const restored = readTranscript(snapshot);
    if (restored.messages.length) {
      try { await restoreSources(path, restored, signal); }
      catch { signal.throwIfAborted(); } // Source access may expire independently of message access.
    }
    signal.throwIfAborted();
    transcript.value = restored;
    loadingHistory.value = false;
    await followTranscript(transcript.value, signal, (last, receive) =>
      streamEvents(path + '/events/stream', () => auth.token, last, receive, signal, () => auth.invalidate()));
  } catch (cause) {
    if (signal.aborted) return;
    loadingHistory.value = false;
    error.value = '暂时无法读取会话，请重新连接。';
    disconnected.value = true;
  }
}

function select(id: string, resetDraft = true) {
  selection.abort();
  selection = new AbortController();
  followLatest.value = true;
  newMessage.value = false;
  loadingHistory.value = false;
  fixedVersion.value = undefined;
  activeId.value = id;
  if (resetDraft) { draft.value = ''; pending = undefined; }
  transcript.value = readTranscript({ eventWatermark: 0, messages: [] });
  disconnected.value = false;
  sending.value = false;
  error.value = '';
  if (!id && props.visible !== false) void nextTick(() => composer.value?.focus());
  if (id && props.visible !== false) void observe(id, combinedSignal(selection.signal, auth.snapshot().signal));
}

watch(() => [props.appCode, props.sessionId] as const, ([, id], old) => {
  if (!old || old[0] !== props.appCode || activeId.value !== id) select(id);
}, { immediate: true, flush: 'sync' });
watch(() => props.visible, visible => {
  if (visible === false) selection.abort();
  else if (visible) select(props.sessionId, false);
});
onBeforeUnmount(() => selection.abort());

async function send(replayOf?: string, historicalText?: string) {
  const text = (historicalText ?? draft.value).trim();
  if (!text || sending.value || disconnected.value || loadingHistory.value || transcript.value.active) return;
  const signal = combinedSignal(selection.signal, auth.snapshot().signal);
  const api = useApi();
  sending.value = true;
  error.value = '';
  try {
    if (!activeId.value) {
      let configuration;
      if (props.bindCurrentExperience) {
        try {
          const experience = await api('/v1/apps/' + encodeURIComponent(props.appCode) + '/experience', 'GET', undefined, signal);
          if (experience?.appCode === props.appCode && typeof experience.configReleaseRef?.configReleaseId === 'string')
            configuration = {configReleaseId: experience.configReleaseRef.configReleaseId};
        } catch (failure:any) {
          if (![403,404,409].includes(failure?.status)) throw failure;
          signal.throwIfAborted();
        }
      }
      const created = await api(collection(), 'POST', configuration, signal);
      signal.throwIfAborted();
      if (typeof created?.sessionId !== 'string' || !created.sessionId) throw Error('缺少会话回执');
      fixedVersion.value = created;
      activeId.value = created.sessionId;
      emit('created', activeId.value, text);
      void observe(activeId.value, signal);
    }
    if (!pending || pending.text !== text || pending.replayOf !== replayOf) pending = { text, id: crypto.randomUUID(), replayOf };
    await api(collection() + '/' + encodeURIComponent(activeId.value) + '/turns', 'POST',
      portalTurnBody(pending.id, text, replayOf), signal);
    signal.throwIfAborted();
    if (!replayOf) draft.value = '';
    pending = undefined;
  } catch (cause) {
    if (!signal.aborted) error.value = "暂时无法确认提交结果。请保留原问题重试以核对同一次提交。";
  } finally {
    if (!signal.aborted) sending.value = false;
  }
}
</script>
<template>
  <section ref="shell" class="conversation chat-pane" :class="{'with-reader':readerTitle}" aria-label="会话对话">
    <SessionVersionNotice :fixed="fixedVersion" :visible="visible" :disabled="sending" @create="select(''); emit('currentVersion')" />
    <div ref="log" class="transcript" @scroll="trackScroll" role="log" aria-live="polite">
      <p v-if="loadingHistory" role="status">正在读取对话…</p>
      <div v-else-if="!transcript.messages.length && !disconnected" class="welcome">
        <h1>{{ displayedName }}</h1>
        <p>{{ displayedWelcome || '今天想了解什么？' }}</p>
        <button v-for="prompt in displayedPrompts.slice(0,3)" :key="prompt.title" type="button" @click="usePrompt(prompt.draft)">{{ prompt.title }}</button>
        <details v-if="displayedPrompts.length > 3" class="more-suggestions"><summary>查看全部能力</summary>
          <button v-for="prompt in displayedPrompts.slice(3)" :key="prompt.title" type="button" @click="usePrompt(prompt.draft)">{{ prompt.title }}</button>
        </details>
      </div>
      <article v-for="(m,index) in transcript.messages" :key="m.seq" :class="m.role">
        <strong class="speaker">{{ m.role === 'user' ? '你' : displayedName }}</strong>
        <p v-if="m.role === 'user'">{{ publicAnswerText(m.text) }}</p>
        <AssistantAnswer v-else :text="m.text" :technical-names="[...transcript.technicalNames]" :reader="workspaceReader ? openReader : undefined" />
        <button v-if="m.role === 'user'" type="button" :disabled="sending" @click="usePrompt(publicAnswerText(m.text))">编辑提问</button>
        <HistoricalReplay v-else-if="m.runId && transcript.messages[index-1]?.role === 'user'" :session="activeId" :run="m.runId"
          :disabled="sending || disconnected || loadingHistory || transcript.active" @requery="send(m.runId,transcript.messages[index-1].text)" />
        <PersonalConfirmationCounts v-if="m.fixedAccount" :key="activeId+'-'+m.seq" :explain="!m.text.includes('接入账号')" />
        <p v-if="previousQueryLabel(m.previousQueryAt)" class="message-sources">{{ previousQueryLabel(m.previousQueryAt) }}</p>
        <details v-if="m.sources?.length" class="message-sources"><summary @click="openSources($event,m.sources)">本轮来源</summary>
          <ul><li v-for="(source,index) in m.sources" :key="index">{{ source }}</li></ul>
        </details>
      </article>
    </div>
    <button v-if="!followLatest" type="button" class="back-latest" @click="latest">回到最新{{ newMessage ? ' · 有新消息' : '' }}</button>
    <ErrorMessage :error="error" />
    <p v-if="transcript.failure" role="status">{{ transcript.failure }}</p>
    <el-button v-if="disconnected" @click="select(activeId, false)">重新连接会话</el-button>
    <div class="conversation-composer">
      <el-input ref="composer" v-model="draft" type="textarea" :rows="2" resize="none" aria-label="对话内容" placeholder="输入消息…"
        @compositionstart="composing = true" @compositionend="composing = false" @keydown="onEnter" />
      <div class="composer-actions"><span>{{ sending ? '正在提交…' : transcript.active ? '正在处理…' : 'Shift + Enter 换行' }}</span>
        <el-button type="primary" :disabled="loadingHistory || sending || transcript.active || disconnected || !draft.trim()" @click="send()">发送</el-button>
      </div>
    </div>
    <SessionTokenMeter :app="appCode" :session="activeId" :active="sending || transcript.active" :visible="visible" />
    <aside v-if="readerTitle" class="workspace-reader" aria-label="对话详情" @keydown.esc.stop.prevent="closeReader()">
      <header><h2>{{readerTitle}}</h2><button ref="readerClose" @click="closeReader()">关闭详情</button></header>
      <div ref="readerBody" class="reader-body assistant-answer"></div>
    </aside>
  </section>
</template>
<style scoped>
.conversation { display: flex; flex-direction: column; gap: var(--sp-3); padding: var(--sp-4); min-height: 0; }
.transcript { flex: 1; overflow-y: auto; }
.conversation > * { width: min(100%, 760px); margin-inline: auto; }
article { margin-bottom: 1.25rem; line-height: 1.65; padding-inline: .5rem; }
article.user { width: fit-content; max-width: 88%; margin-left: auto; padding: .6rem 1rem; border-radius: 1rem; background: var(--brand-primary-light); }
article > .speaker { display: block; margin-bottom: .25rem; font-size: .875rem; }
article p { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.welcome { margin: 12vh auto 2rem; text-align: center; }
.welcome h1 { font-size: 26px; }
.welcome button, .back-latest { padding: 6px 12px; border: 1px solid var(--line); border-radius: 8px; color: var(--ink); background: var(--surface); cursor: pointer; }
.welcome button { margin: 4px; }
.more-suggestions { margin-top: 8px; }
.more-suggestions summary { color: var(--muted); cursor: pointer; }
.conversation > .back-latest { width: fit-content; }
.transcript { min-height: 0; min-width: 0; padding: 4px; }
.conversation-composer { border-radius: 12px; border: 1px solid var(--line); padding: 8px; background: var(--surface); box-sizing: border-box; }
.conversation-composer :deep(textarea) { box-shadow: none; }
.composer-actions { display: flex; align-items: center; justify-content: space-between; gap: 8px; font-size: 12px; color: var(--muted); padding: 2px 4px; }
.conversation > .token-meter-host { margin-top: calc(-1 * var(--sp-3) + 1px); }
.message-sources { font-size: 13px; margin-top: 5px; color: var(--muted); }
.message-sources summary { cursor: pointer; }
.conversation.with-reader { position:relative; padding-inline-end:calc(min(40%,480px) + var(--sp-4)); }
.conversation > .workspace-reader { position:absolute; inset:0 0 0 auto; width:min(40%,480px); margin:0; background:var(--surface); color:var(--ink); border-inline-start:1px solid var(--line); display:flex; flex-direction:column; box-sizing:border-box; padding:16px; }
.workspace-reader header { display:flex; align-items:center; justify-content:space-between; gap:12px; }
.workspace-reader h2 { margin:0; font-size:18px; }
.workspace-reader button { background:var(--surface); color:var(--ink); border:1px solid var(--line); border-radius:8px; padding:6px 10px; cursor:pointer; }
.reader-body { overflow:auto; min-height:0; padding-block:16px; }
@media(max-width:1199px){.conversation.with-reader{padding-inline-end:var(--sp-4)}.conversation > .workspace-reader{width:min(100%,480px)}}
</style>
