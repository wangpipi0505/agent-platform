<script setup lang="ts">
import ErrorMessage from "../../shared/components/ErrorMessage.vue";
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useApi, useAuth, login } from "../../shared/api";
import { truncateTitle } from "../../shared/api-session";
import { connectHostChannel, type HostChannelHandle } from "./host-channel";
import { useTheme } from "../../shared/theme";
import { promptDraft } from "../../assistant.js/src/experience";
import SessionList from "./SessionList.vue";
import MyMemories from "./MyMemories.vue";
import AssistantChat from "./AssistantChat.vue";
import PortalConversation from "../../shared/PortalConversation.vue";
import { createPortalSession, trustedPortal } from "../../shared/portal-auth";
import BrowserLogin from "../../shared/BrowserLogin.vue";
import { browserPortal, browserPortalEnabled, browserSecureUrl, logoutBrowser } from "../../shared/browser-portal";
import type { SessionView } from "./demo-flow";
import { demoFlowEnabled } from "./demo-flow";

const auth = useAuth();
const provider = trustedPortal(window as Window & { agentPlatformPortal?: unknown });
const httpsPort = import.meta.env.VITE_BROWSER_LOGIN_HTTPS_PORT as string | undefined;
const portalMode = import.meta.env.VITE_AUTH_MODE === 'portal';
const browserLogin = portalMode && !provider && browserPortalEnabled(httpsPort);
const secureUrl = portalMode && !provider && httpsPort ? browserSecureUrl(location.href, httpsPort) : undefined;
const portal = provider || portalMode
  ? createPortalSession(auth, browserLogin ? browserPortal : provider, {mode: 'portal', renewBrowserSession: browserLogin}) : undefined;
onMounted(() => {
  if (secureUrl) { location.replace(secureUrl.href); return; }
  if (portal) void portal.connect();
});
onBeforeUnmount(() => portal?.dispose());
// F4-4 亮色切换（方案 §7.3）：顶栏按钮翻转 dark/light 并持久 localStorage，初始跟随系统。
// U11 注：admin AppShell 顶栏三选已由 U13-b 交付（其 f4-04 断言口径=webapp 保持本二态
// 翻转 toggleTheme），本端维持二态不重复改形。
const { resolved: themeResolved, toggleTheme, dispose: disposeTheme } = useTheme();
onBeforeUnmount(disposeTheme);
const error = ref("");
const signingOut = ref(false);

async function leave() {
  if (signingOut.value) return;
  signingOut.value = true;
  error.value = "";
  try {
    await logoutBrowser();
    auth.invalidate(undefined, "signed-out", "已退出，请重新登录");
  } catch {
    error.value = "退出失败，请重试";
  } finally {
    signingOut.value = false;
  }
}
/** 走查 10 号 S6：空编码守卫放行 demo 模式（?demo=1 / VITE_DEMO_MODE）。 */
const demo = demoFlowEnabled();
const code = decodeURIComponent(
  location.pathname.split("/").filter(Boolean).pop() || "",
);
let hostChannel: HostChannelHandle | null = null;
onMounted(() => {
  hostChannel = connectHostChannel({ appCode: code });
});
watch(
  () => auth.token,
  (token) => {
    if (token) hostChannel?.notifyOpened();
  },
);
onBeforeUnmount(() => hostChannel?.close());
async function enter() {
  if (portal) { await portal.connect(); return; }
  try {
    auth.token = await login();
  } catch (e: any) {
    error.value = e.message;
  }
}

/** F4-1/F4-2 侧栏：会话列表（切换/新建）与我的记忆两 tab；<768px 侧栏收抽屉（前端稿 §5.4 断点）。 */
const sideTab = ref<"sessions" | "memories">("sessions");
const drawerOpen = ref(false);
const narrow = ref(false);
let mediaQuery: MediaQueryList | null = null;
function onMediaChange(e: MediaQueryListEvent) {
  narrow.value = e.matches;
  if (!e.matches) drawerOpen.value = false;
}
const stopMedia = () => mediaQuery?.removeEventListener("change", onMediaChange);

/** 当前会话（sessionId=""=新建草稿）；新建会话首次发送后由 session-created 回填侧栏。 */
const current = ref<SessionView | null>(null);
const localRows = ref<SessionView[]>([]);
const surface = ref<'task' | 'chat' | 'diagnostics'>('chat');
const draftGeneration = ref(0);
const taskOpened = ref(false);
watch(surface, value => { if (value !== 'chat') taskOpened.value = true; });
const assistantName = ref("智能助手");
const welcomeText = ref("");
const prompts = ref<{title: string; draft: string}[]>([]);
const owner = () => [auth.user?.tenantId ?? "", auth.user?.principalId ?? auth.user?.id ?? "", code].join("/");
function remember(row: SessionView | null) {
  history.replaceState({...history.state, assistantSelection: row?.sessionId ? {owner: owner(), sessionId: row.sessionId} : null}, "");
}
watch(() => auth.token, async token => {
  if (!token) return;
  const selected = history.state?.assistantSelection;
  if (selected?.owner === owner() && typeof selected.sessionId === "string") current.value =
    {appCode:code, sessionId:selected.sessionId, title:"历史对话", lastActiveAt:"", state:""};
  const scope = auth.snapshot();
  try {
    const xp = await useApi()("/v1/apps/" + encodeURIComponent(code) + "/experience");
    if (!scope.current() || xp?.appCode !== code) return;
    assistantName.value = typeof xp.title === "string" && xp.title || "智能助手";
    welcomeText.value = typeof xp.welcomeText === "string" ? xp.welcomeText : "";
    const recommended = (Array.isArray(xp.prompts) ? xp.prompts : []).filter((p: any) => typeof p?.title === "string")
      .slice(0, 16).map((p: any) => ({title:p.title, draft:promptDraft(p)}));
    const capabilities = (Array.isArray(xp.capabilities) ? xp.capabilities : []).filter((c: any) => typeof c?.label === "string")
      .slice(0, 32).map((c: any) => ({title:c.label, draft:c.label}));
    const combined = [...recommended, ...capabilities];
    prompts.value = combined.filter((prompt, i) => combined.findIndex(item => item.title === prompt.title) === i);
  } catch { /* The brand-free path uses the standard assistant name and greeting. */ }
}, {immediate: true});
function openChat() {
  surface.value = 'chat';
}
watch(() => auth.generation, () => {
  remember(null);
  current.value = null;
  taskOpened.value = false;
  surface.value = "chat";
  assistantName.value = "智能助手";
  welcomeText.value = "";
  prompts.value = [];
  localRows.value = [];
});
function selectRow(row: SessionView) {
  surface.value = demo && row.sessionId.startsWith('sess-demo-') ? 'task' : 'chat';
  remember(row);
  current.value = row;
  drawerOpen.value = false;
}
function returnToTaskOrigin(id: string) {
  selectRow(localRows.value.find(row => row.sessionId === id) ??
    {appCode:code, sessionId:id, title:"历史对话", lastActiveAt:"", state:""});
}
function createSession() {
  surface.value = "chat";
  draftGeneration.value++;
  remember(null);
  current.value = { sessionId: "", title: "新会话", lastActiveAt: "", state: "活跃", appCode: code };
  sideTab.value = "sessions";
  drawerOpen.value = false;
}
function onSessionCreated(sessionId: string, title: string) {
  const row: SessionView = {
    sessionId,
    title: truncateTitle(title),
    lastActiveAt: new Date().toISOString(),
    state: "活跃",
    appCode: code,
  };
  localRows.value.unshift(row);
  remember(row);
  current.value = row;
}

/** 消息操作「保存为记忆」→侧栏我的记忆保存表单（回填正文+当前会话 ID）。 */
const memoriesRef = ref<InstanceType<typeof MyMemories>>();
async function openMemoryForm(text: string) {
  sideTab.value = "memories";
  if (narrow.value) drawerOpen.value = true;
  await nextTick();
  memoriesRef.value?.openSaveForm({ content: text, sessionId: current.value?.sessionId ?? "" });
}

onMounted(() => {
  mediaQuery = matchMedia("(max-width: 768px)");
  narrow.value = mediaQuery.matches;
  mediaQuery.addEventListener("change", onMediaChange);
});
onBeforeUnmount(stopMedia);
</script>
<template>
  <!-- 走查 10 号 S6 补强：直开根路径（无应用编码）不再发起注定被网关兜底拒绝的调用，
       给出可行动中文指引（demo 模式放行）。业务入口 URL 配方=/<应用编码>。 -->
  <div v-if="!code && !demo" class="panel" role="alert">
    <h1>缺少应用编码</h1>
    <p class="muted">
      业务助手按应用编码访问：URL 路径需携带应用编码，如 <code>/satellite-planning-assistant</code>；
      可从管理台「智能体管理」的应用详情复制入口链接。
    </p>
  </div>
  <div v-else class="app">
    <header class="topbar">
      <span class="topbar-left">
        <el-button
          v-if="narrow && auth.token"
          class="menu-btn"
          size="small"
          @click="drawerOpen = true"
        >
          会话/记忆
        </el-button>
        <el-button v-if="auth.token" :aria-pressed="surface === 'chat'" @click="openChat">会话对话</el-button>
        <el-button v-if="auth.token" :aria-pressed="surface === 'task'" @click="surface = 'task'">执行任务</el-button>
        <strong class="brand-title">{{ assistantName }}</strong>
        <el-button v-if="auth.can('admin')" text size="small" @click="surface = 'diagnostics'">用量诊断</el-button>
        <el-button v-if="auth.token && browserLogin" text :loading="signingOut" @click="leave">退出</el-button>
        <ErrorMessage v-if="auth.token && error" :error="error" />
      </span>
      <!-- F4-4 亮色切换：与 admin 顶栏同源（shared/theme.ts），解析结果间翻转并持久覆盖。
           U11 注：admin 三选由 U13-b 交付；webapp 维持二态翻转（f4-04 断言口径）。 -->
      <el-button
        text
        size="small"
        class="theme-toggle"
        data-testid="theme-toggle"
        :title="themeResolved === 'dark' ? '切换为亮色主题' : '切换为暗色主题'"
        :aria-label="'切换主题，当前' + (themeResolved === 'dark' ? '暗色' : '亮色')"
        @click="toggleTheme"
        >{{ themeResolved === "dark" ? "☾ 暗色" : "☀ 亮色" }}</el-button
      >
    </header>
    <main class="assistant-shell">
      <div v-if="!auth.token" class="panel">
        <h1>开始对话</h1>
        <BrowserLogin v-if="browserLogin && auth.connection !== 'connecting'" @signed-in="enter" />
        <a v-else-if="secureUrl" :href="secureUrl.href">前往助手安全登录</a>
        <template v-else>
          <el-button v-if="!browserLogin" type="primary" @click="enter">{{ portal ? '连接门户' : '开发登录' }}</el-button>
          <p v-if="error || auth.notice" role="alert">{{ error || auth.notice }}</p>
        </template>
      </div>
      <template v-else>
        <aside :class="['sidebar', { open: drawerOpen }]">
          <nav class="side-tabs" aria-label="侧栏切换">
            <button
              type="button"
              :class="['side-tab', { active: sideTab === 'sessions' }]"
              @click="sideTab = 'sessions'"
            >
              会话
            </button>
            <button
              type="button"
              :class="['side-tab', { active: sideTab === 'memories' }]"
              @click="sideTab = 'memories'"
            >
              我的记忆
            </button>
          </nav>
          <SessionList
            v-show="sideTab === 'sessions'"
            :app-code="code"
            :active-id="current?.sessionId ?? ''"
            :local-rows="localRows"
            @select="selectRow"
            @create="createSession"
          />
          <KeepAlive :key="auth.generation">
            <MyMemories
              v-if="sideTab === 'memories'"
              ref="memoriesRef"
              :app-code="code"
              :session-id="current?.sessionId ?? ''"
            />
          </KeepAlive>
        </aside>
        <div
          v-if="narrow && drawerOpen"
          class="scrim"
          @click="drawerOpen = false"
        />
        <PortalConversation v-show="surface === 'chat'" :visible="surface === 'chat'" :key="auth.generation + '-' + draftGeneration" :app-code="code"
          :assistant-name="assistantName" :welcome="welcomeText" :prompts="prompts"
          :session-id="current?.sessionId || ''" bind-current-experience workspace-reader @created="onSessionCreated" @current-version="createSession" />
        <AssistantChat v-if="taskOpened" v-show="surface !== 'chat'" :key="auth.generation" :app-code="code" :diagnostics="surface === 'diagnostics' && auth.can('admin')"
          class="chat-pane"
          :session="current"
          @save-memory="openMemoryForm"
          @return-session="returnToTaskOrigin"
          @session-created="onSessionCreated"
        />
      </template>
    </main>
  </div>
</template>
<style scoped>
.app {
  height: 100dvh;
  display: grid;
  grid-template-rows: auto 1fr;
}
.topbar-left {
  display: flex;
  align-items: center;
  gap: 0.75rem;
}
.assistant-shell {
  min-height: 0;
  display: grid;
  grid-template-columns: 17rem minmax(0, 1fr);
}
.sidebar {
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: var(--sp-3);
  padding: var(--sp-3);
  background: var(--nav);
  border-right: 1px solid var(--line);
}
.side-tabs {
  display: flex;
  gap: var(--sp-1);
}
.side-tab {
  flex: 1;
  padding: var(--sp-2);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  color: var(--nav-text);
  cursor: pointer;
  font-size: var(--text-meta);
}
.side-tab.active {
  background: var(--nav-active-bg);
  color: var(--nav-text-active);
  border-color: var(--brand-primary);
}
.chat-pane {
  min-width: 0;
  min-height: 0;
}
.scrim {
  position: fixed;
  inset: 0;
  background: var(--el-mask-color);
  z-index: 20;
}
.menu-btn {
  display: none;
}
/* 窄屏断点（前端稿 §5.4）：<768px 会话列表收抽屉，主列占满、无 clamp 固定宽。 */
.brand-title { order: -1; margin-inline-end: .75rem; }
@media (min-width: 769px) and (max-width: 1100px) { .assistant-shell { grid-template-columns: 14rem minmax(0, 1fr); } }
@media (max-width: 768px) {
  .topbar {
    height: auto;
    min-height: 3.5rem;
    padding: var(--sp-2);
    gap: var(--sp-1);
  }
  .topbar-left {
    min-width: 0;
    flex-wrap: wrap;
    gap: var(--sp-2);
    overflow-wrap: anywhere;
  }
  .topbar-left .el-button {
    margin-left: 0;
  }
  .topbar-left .muted {
    display: none;
  }
  .assistant-shell {
    grid-template-columns: minmax(0, 1fr);
  }
  .sidebar {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    width: min(80vw, 20rem);
    z-index: 30;
    transform: translateX(-100%);
    transition: transform var(--motion-base, 200ms) var(--motion-ease, ease); /* U11 动效 token（抽屉展开） */
  }
  .sidebar.open {
    transform: translateX(0);
  }
  .menu-btn {
    display: inline-flex;
  }
}
</style>
