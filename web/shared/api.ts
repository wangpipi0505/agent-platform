import axios from "axios";
import { defineStore, getActivePinia } from "pinia";
import { ref, shallowRef, onScopeDispose, getCurrentScope } from "vue";
export type SessionScope = { signal: AbortSignal; current: () => boolean };
export type PortalIdentity = {
  tenantId: string;
  principalId: string;
  roles: string[];
  expiresAt: string;
  capabilities?: string[];
  pages?: string[];
};
export function checkScope(scope?: SessionScope) {
  if (scope && (scope.signal.aborted || !scope.current()))
    throw new DOMException('会话已停止，请重新连接', 'AbortError');
}
export function combinedSignal(a: AbortSignal, b: AbortSignal): AbortSignal;
export function combinedSignal(a?: AbortSignal, b?: AbortSignal): AbortSignal | undefined;
export function combinedSignal(a?: AbortSignal, b?: AbortSignal): AbortSignal | undefined {
  if (!a || !b || a === b) return a || b;
  if (typeof AbortSignal.any === "function") return AbortSignal.any([a, b]);
  if (a.aborted) return a;
  if (b.aborted) return b;

  // 任一来源取消时一起移除监听，老浏览器也保留会话和页面取消语义。
  const combined = new AbortController();
  const options = { once: true, signal: combined.signal };
  a.addEventListener("abort", () => combined.abort(a.reason), options);
  b.addEventListener("abort", () => combined.abort(b.reason), options);
  return combined.signal;
}
export const useAuth = defineStore("auth", () => {
  const token = ref("");
  const roles = ref<string[]>([]);
  const user = ref<any>();
  const generation=ref(0),controller=shallowRef(new AbortController());
  const connection=ref('idle'),notice=ref('');
  let timer: ReturnType<typeof setTimeout> | undefined;
  function snapshot() {
    const expected=generation.value,signal=controller.value.signal;
    return {generation:expected,signal,current:()=>generation.value===expected&&!signal.aborted};
  }
  function invalidate(expected=generation.value,state='unauthenticated',message='会话已失效，请重新连接') {
    if(expected!==generation.value)return false;
    generation.value++;
    controller.value.abort();controller.value=new AbortController();
    clearTimeout(timer);timer=undefined;
    token.value='';roles.value=[];user.value=undefined;
    connection.value=state;notice.value=message;
    return true;
  }
  function install(expected:number,candidate:string,identity:PortalIdentity) {
    if(expected!==generation.value||controller.value.signal.aborted)return false;
    const deadline=Date.parse(identity.expiresAt),lifetime=deadline-Date.now();
    if(!Number.isFinite(lifetime)||lifetime<=0){invalidate(expected,'expired','会话已到期，请重新连接');return false;}
    // Freeze the verified remaining lifetime at installation. A later wall-clock
    // rollback cannot extend this monotonic upper bound; a forward jump may shorten it.
    const monotonicDeadline=performance.now()+lifetime;
    token.value=candidate;user.value=identity;roles.value=[...identity.roles];
    connection.value='authenticated';notice.value='';
    const expire=()=>{
      if(expected!==generation.value)return;
      const remaining=Math.min(deadline-Date.now(),monotonicDeadline-performance.now());
      if(remaining<=0)invalidate(expected,'expired','会话已到期，请重新连接');
      else timer=setTimeout(expire,Math.min(60_000,remaining));
    };
    clearTimeout(timer);expire();return true;
  }
  // UI visibility is not authorization. Every action is still verified by the backend Actor.
  const can = (permission: string) => {
    if (!token.value) return false;
    const capabilities = (user.value as PortalIdentity | undefined)?.capabilities;
    if (capabilities && permission === "edit") return capabilities.includes("agent.build");
    const role = ({ edit: "EDITOR", approve: "APPROVER", admin: "ADMIN" } as Record<string, string>)[permission];
    return roles.value.includes("ADMIN") || roles.value.includes(role);
  };
  return { token, roles, user, can, generation, connection, notice, snapshot, invalidate, install };
});
export function createApi(
  token: () => string,
  transport: typeof fetch = axiosTransport,
  onUnauthorized?: () => void,
  scope?: SessionScope,
) {
  return async <T = any>(
    path: string,
    method = "GET",
    body?: unknown,
    signal?: AbortSignal,
    decoder?: (text: string) => any,
  ): Promise<T> => {
    checkScope(scope);
    signal=combinedSignal(signal,scope?.signal);
    signal?.throwIfAborted();
    const requestToken = token() || (typeof import.meta.env?.VITE_MOCK === 'string' && import.meta.env.VITE_MOCK !== 'false' ? 'mock-token-demo' : '');
    if (!requestToken) throw new Error("请先登录");
    let response:Response;
    try { response = await transport(path, {
      method,
      signal,
      headers: {
        Authorization: `Bearer ${requestToken}`,
        "Content-Type": "application/json",
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      credentials:'omit',
    }); } catch(error) { checkScope(scope);signal?.throwIfAborted();throw error; }
    checkScope(scope);
    signal?.throwIfAborted();
    let envelope;
    try { envelope = decoder && response.ok ? decoder(await response.text()) : await response.json(); }
    catch (error: any) {
      checkScope(scope);signal?.throwIfAborted();
      if (error?.code) throw error;
      envelope = { message: `服务返回不可读响应 (${response.status})` };
    }
    signal?.throwIfAborted();
    checkScope(scope);
    if (!response.ok || envelope?.code !== "OK") {
      envelope = envelope || {};
      // A stopped request or an earlier login must never revoke the current login.
      if (response.status === 401 && token() === requestToken) onUnauthorized?.();
      const error: any = new Error(
        response.status===401?'会话已失效，请重新连接':
        response.status===403?'当前账号没有此操作权限，请联系管理员。':
        response.status===503&&['IAM_AUTHORITY_UNAVAILABLE','PORTAL_SESSION_UNAVAILABLE'].includes(envelope.code)?'授权服务暂不可用，请稍后手动重试':
        String(envelope.code).startsWith("SYS-")
          ? "系统繁忙，请稍后重试"
          : envelope.userMessage || envelope.message || `请求失败 (${response.status})`,
      );
      error.traceId = envelope.traceId || response.headers.get('X-Trace-Id') || undefined;
      error.status = response.status;
      error.code = envelope.code;
      error.category = response.status === 401 || response.status === 403 ? 'AUTH' : envelope.category;
      // 仅携带服务端明确布尔值；鉴权拒绝恒为不可重试，不新增自动重发行为。
      error.retryable = response.status === 401 || response.status === 403
        ? false : typeof envelope.retryable === 'boolean' ? envelope.retryable : undefined;
      error.userMessage = error.message;
      throw error;
    }
    return envelope.data;
  };
}
export function useApi() {
  const auth = useAuth();
  const session=auth.snapshot();
  // An old component cannot use a new identity in a continuation after an await.
  const disposed=new AbortController();
  if(getCurrentScope())onScopeDispose(()=>disposed.abort());
  const scope={signal:combinedSignal(session.signal,disposed.signal)!,current:session.current};
  // A28/Mock：VITE_MOCK=true 时替换传输层为 mock，全页面脱离后端可用。
  const mock = typeof import.meta.env?.VITE_MOCK === 'string' && import.meta.env.VITE_MOCK !== 'false';
  const transport = mock
    ? async (...args: Parameters<typeof fetch>) => {
        const { mockTransport } = await import('./mock-transport');
        return mockTransport(...args);
      }
    : axiosTransport;
  return createApi(
    () => auth.token,
    transport,
    () => {
      auth.invalidate(session.generation);
    },scope,
  );
}
export async function login() {
  // A28/Mock：VITE_MOCK=true 跳过真实登录，返回演示 token + 身份。
  if (typeof import.meta.env?.VITE_MOCK === 'string' && import.meta.env.VITE_MOCK !== 'false') {
    const pinia=getActivePinia(),auth=pinia?useAuth(pinia):undefined;
    if (auth) {
      auth.roles=['ADMIN','EDITOR','APPROVER'];
      auth.user={id:'u-demo',displayName:'演示用户'};
    }
    return 'mock-token-demo';
  }
  const pinia=getActivePinia(),auth=pinia?useAuth(pinia):undefined,scope=auth?.snapshot();
  const r = await fetch("/auth/dev-token", { method: "POST",credentials:'omit',signal:scope?.signal });
  checkScope(scope);
  const e = await r.json().catch(() => {
    throw new Error("网关登录服务不可用，请确认开发环境网关已启动后重试");
  });
  checkScope(scope);
  if (!r.ok || e.code !== "OK") throw new Error(e.message || "开发登录失败");
  const token = e.data?.accessToken || e.data?.token || e.data;
  if (typeof token !== "string") throw new Error("登录接口没有返回 token");
  if (auth) {
    auth.roles = Array.isArray(e.data?.user?.roles) ? e.data.user.roles : [];
    auth.user = e.data?.user;
  }
  return token;
}

export async function axiosTransport(
  url: RequestInfo | URL,
  options?: RequestInit,
): Promise<Response> {
  const response = await axios.request({
    url: String(url),
    method: options?.method || "GET",
    headers: options?.headers as Record<string, string>,
    data: options?.body,
    signal: options?.signal ?? undefined,
    responseType: "text",
    validateStatus: () => true,
    adapter:'fetch',
    withCredentials:false,
  });
  return new Response(response.data, {
    status: response.status,
    headers: response.headers as Record<string, string>,
  });
}

/**
 * INT-08：配置管理台客户端。
 *
 * 新端点还没有进入 `shared/routes.ts` 的生成类型（生成链在 P 窗口补齐），所以路径与本地类型
 * 集中在本文件，页面不直接拼 URL。等生成链产出后再用 `satisfies keyof paths` 收紧。
 * 这里只做传输，不做形状校验；形状解析在 pages/integration/integration-console.ts，
 * 解析失败会抛可读错误，而不是把 unknown 直接渲染。
 */
export type ApiCall = <T = any>(
  path: string,
  method?: string,
  body?: unknown,
  signal?: AbortSignal,
  decoder?: (text: string) => any,
) => Promise<T>;

export const integrationPaths = {
  applications: "/admin/apps",
  connectionProfiles: "/admin/connection-profiles",
  environmentBindings: "/admin/environment-bindings",
  integrationProfiles: "/admin/integration-profiles",
  configReleases: "/admin/config-releases",
  experiences: (appCode: string) =>
    `/admin/apps/${encodeURIComponent(appCode)}/experiences`,
  applicationCredential: (appCode: string) =>
    `/admin/apps/${encodeURIComponent(appCode)}/integration`,
} as const;

export function integrationClient(call: ApiCall) {
  const post = (path: string, body?: unknown) =>
    call<unknown>(path, "POST", body ?? {});
  const tenantPath = (base: string, id: string) =>
    `${base}/${encodeURIComponent(id)}`;
  return {
    applications: () => call<unknown>(integrationPaths.applications),
    connectionProfiles: () => call<unknown>(integrationPaths.connectionProfiles),
    createConnectionProfile: (body: unknown) =>
      post(integrationPaths.connectionProfiles, body),
    reviseConnectionProfile: (profileId: string, body: unknown) =>
      post(tenantPath(integrationPaths.connectionProfiles, profileId), body),
    approveConnectionProfile: (profileId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.connectionProfiles, profileId)}/approve`, body),
    disableConnectionProfile: (profileId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.connectionProfiles, profileId)}/disable`, body),
    connectionProfileGrants: (profileId: string, revision: number) =>
      call<unknown>(
        `${tenantPath(integrationPaths.connectionProfiles, profileId)}/versions/${revision}/grants`,
      ),
    environmentBindings: () => call<unknown>(integrationPaths.environmentBindings),
    createEnvironmentBinding: (body: unknown) =>
      post(integrationPaths.environmentBindings, body),
    reviseEnvironmentBinding: (bindingId: string, body: unknown) =>
      post(tenantPath(integrationPaths.environmentBindings, bindingId), body),
    approveEnvironmentBinding: (bindingId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.environmentBindings, bindingId)}/approve`, body),
    disableEnvironmentBinding: (bindingId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.environmentBindings, bindingId)}/disable`, body),
    experience: (appCode: string) =>
      call<unknown>(integrationPaths.experiences(appCode)),
    createExperience: (appCode: string, body: unknown) =>
      post(integrationPaths.experiences(appCode), body),
    reviseExperience: (appCode: string, body: unknown) =>
      post(`${integrationPaths.experiences(appCode)}/versions`, body),
    approveExperience: (appCode: string, body?: unknown) =>
      post(`${integrationPaths.experiences(appCode)}/approve`, body),
    disableExperience: (appCode: string, body?: unknown) =>
      post(`${integrationPaths.experiences(appCode)}/disable`, body),
    integrationProfiles: (appCode: string) =>
      call<unknown>(
        `${integrationPaths.integrationProfiles}?appCode=${encodeURIComponent(appCode)}`,
      ),
    createIntegrationProfile: (body: unknown) =>
      post(integrationPaths.integrationProfiles, body),
    reviseIntegrationProfile: (profileId: string, body: unknown) =>
      post(`${tenantPath(integrationPaths.integrationProfiles, profileId)}/versions`, body),
    approveIntegrationProfile: (profileId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.integrationProfiles, profileId)}/approve`, body),
    disableIntegrationProfile: (profileId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.integrationProfiles, profileId)}/disable`, body),
    configReleases: (appCode: string) =>
      call<unknown>(
        `${integrationPaths.configReleases}?appCode=${encodeURIComponent(appCode)}`,
      ),
    configRelease: (releaseId: string) =>
      call<unknown>(tenantPath(integrationPaths.configReleases, releaseId)),
    createConfigRelease: (body: unknown) =>
      post(integrationPaths.configReleases, body),
    validateConfigRelease: (releaseId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.configReleases, releaseId)}/validate`, body),
    approveConfigRelease: (releaseId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.configReleases, releaseId)}/approve`, body),
    activateConfigRelease: (releaseId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.configReleases, releaseId)}/activate`, body),
    disableConfigRelease: (releaseId: string, body?: unknown) =>
      post(`${tenantPath(integrationPaths.configReleases, releaseId)}/disable`, body),
    applicationCredential: (appCode: string) =>
      call<unknown>(integrationPaths.applicationCredential(appCode)),
  };
}

export type IntegrationClient = ReturnType<typeof integrationClient>;
