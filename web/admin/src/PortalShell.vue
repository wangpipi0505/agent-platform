<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, provide } from 'vue';
import App from './App.vue';
import BrowserLogin from '../../shared/BrowserLogin.vue';
import LocalLogin from './LocalLogin.vue';
import { browserPortal, browserPortalEnabled, browserSecureUrl, logoutBrowser } from '../../shared/browser-portal';
import {useAuth} from '../../shared/api';
import {createPortalSession,type PortalTokenProvider} from '../../shared/portal-auth';
import {installPageAccessAuth} from './page-access';
const props=defineProps<{provider?:PortalTokenProvider;mode:'portal'|'dev';configurationError?:string}>();
const auth=useAuth();
// MNT-02子步1：向路由守卫桥接已验证主体状态（读实时 auth，不复制会话数据）。
installPageAccessAuth(() => ({ hasToken: !!auth.token, roles: auth.roles, pages: auth.user?.pages }));
// A28/Mock：演示模式下 dev 登录与身份读取改由 mock 传输器应答；正常构建保持原生 fetch。
const mock=typeof import.meta.env?.VITE_MOCK==='string'&&import.meta.env.VITE_MOCK!=='false';
const transport=mock?async(...args:Parameters<typeof fetch>)=>{
  const {mockTransport}=await import('../../shared/mock-transport');
  return mockTransport(...args);
}:undefined;
const httpsPort = import.meta.env.VITE_BROWSER_LOGIN_HTTPS_PORT as string | undefined;
const browserLogin = props.mode === 'portal' && !props.provider && !mock && browserPortalEnabled(httpsPort);
const secureUrl = props.mode === 'portal' && !props.provider && !mock && httpsPort
  ? browserSecureUrl(location.href, httpsPort) : undefined;
const portal = createPortalSession(auth, browserLogin ? browserPortal : props.provider, { mode: props.mode, transport, renewBrowserSession: browserLogin });
// U18 统一登录门户兜底（台账 v1.214）：门户桥接缺失（直开浏览器）时不再一条路憋死——
// 本登录表单接住会话；BrowserLogin（HTTPS 浏览器登录）若配置则仍优先。
const localLoginAvailable = computed(() => props.mode === 'portal' && !props.provider && !props.configurationError && !browserLogin && !secureUrl);
if (browserLogin) provide('platform-browser-logout', logoutBrowser);
onMounted(()=>{
  if (props.configurationError) return;
  if (secureUrl) { location.replace(secureUrl.href); return; }
  // 只有显式指定的 E2 开发入口自动发起连接，权限仍由网关按工作站来源签发。
  const devAutoLogin = props.mode === 'dev' && location.origin === import.meta.env.VITE_DEV_AUTO_LOGIN_ORIGIN;
  if (mock || props.mode === 'portal' || devAutoLogin) void portal.connect();
});
onBeforeUnmount(portal.dispose);
</script>
<template>
  <App v-if="auth.token" :key="auth.generation" />
  <div v-else class="login" data-testid="portal-entry">
    <section class="panel portal-entry">
      <div class="muted">AGENT PLATFORM · V1.2</div>
      <h1>智能体构建工作台</h1>
      <p class="muted">从模型与技能出发，将业务流程编排为可调试、可评测、可发布的智能体。</p>
      <BrowserLogin v-if="browserLogin && auth.connection !== 'connecting'" @signed-in="portal.connect" />
      <a v-else-if="secureUrl" :href="secureUrl.href">前往工作台安全登录</a>
      <!-- U18：门户身份缺失 → 本机登录表单（不再只给一句"请从门户打开工作台"） -->
      <template v-else-if="localLoginAvailable && auth.connection === 'missing'">
        <p class="muted" data-testid="portal-notice">门户会话未接入：可从门户进入，或使用平台账号在本页登录。</p>
        <LocalLogin :login="portal.loginPassword" :notice="auth.notice" />
      </template>
      <p v-else :role="auth.connection==='connecting'?'status':'alert'" data-testid="portal-notice">{{configurationError||auth.notice||(mode==='dev'?'开发登录仅用于显式配置的隔离开发环境':'正在连接门户会话…')}}</p>
      <el-button v-if="!configurationError && !browserLogin && !secureUrl && (mode==='dev'||auth.connection!=='missing')" type="primary" :aria-busy="auth.connection==='connecting'" @click="portal.connect" data-testid="portal-reconnect">{{mode==='dev'?'进入开发工作台':'重新连接'}}</el-button>
      <p v-if="!browserLogin && !secureUrl" class="muted">身份变化会清除本页未保存内容。</p>
    </section>
  </div>
</template>
<style scoped>
.portal-entry{width:min(32rem,calc(100vw - 2rem));overflow-wrap:anywhere}
.portal-entry h1{margin-top:1rem}
</style>
