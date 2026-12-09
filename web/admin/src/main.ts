import { installPermissions } from "../../shared/permission";
import { createApp } from "vue";
import { createPinia } from "pinia";
import ElementPlus from "element-plus";
// U08（列表页规范 V2 分页行）：管理台组件文案挂中文 locale——分页「共 N 条 / 条/页 / 前往」
// 等组件内置文案随 U16 全站中文口径出中文（此前为 element-plus 默认英文）。
import zhCn from "element-plus/es/locale/lang/zh-cn";
import "element-plus/dist/index.css";
// UI-01：Element Plus 暗色基底（html.dark 作用域）须在语义覆盖 tokens.css 之前导入。
import "element-plus/theme-chalk/dark/css-vars.css";
import "../../shared/tokens.css";
// F4-4 亮色切换引导（方案 §7.3"暗色默认，亮色可切"）：偏好持久 localStorage，初始跟随系统；
// 挂载前上屏避免主题闪烁；dark/light 互斥挂类，顶栏开关见 shared/theme.ts useTheme。
import { initTheme } from "../../shared/theme";
initTheme(document);
import PortalShell from "./PortalShell.vue";
import { router } from "./router";
import {portalMode,trustedPortal} from '../../shared/portal-auth';
// Capture the host's explicit provider before mounting, without waiting for its ticket.
const provider=trustedPortal(window as Window & {agentPlatformPortal?:unknown});
let mode:'portal'|'dev'='portal',configurationError='';
try{mode=portalMode(import.meta.env.VITE_AUTH_MODE);}catch(e:any){configurationError=e.message;}
const app = createApp(PortalShell,{provider,mode,configurationError}).use(createPinia()).use(router).use(ElementPlus,{locale:zhCn});
installPermissions(app);
app.mount("#app");
