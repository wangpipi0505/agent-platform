import {createApi, checkScope, type PortalIdentity, type SessionScope, type useAuth} from './api';
import {watch} from 'vue';
export interface PortalTokenProvider {
  getAccessToken(): Promise<string>;
  onSessionChanged(listener: () => void): () => void;
}
export function portalMode(mode?:string):'portal'|'dev' {
  if(mode===undefined||mode===''||mode==='portal')return 'portal';
  if(mode==='dev')return 'dev';
  throw Error('VITE_AUTH_MODE 无效，请配置 portal 或 dev');
}
// The same-origin embedding host is the trust boundary. The server verifies
// every token; URL, storage and postMessage are never identity providers.
export function trustedPortal(host:{agentPlatformPortal?:unknown}):PortalTokenProvider|undefined {
  const value=host.agentPlatformPortal as PortalTokenProvider|undefined;
  if(!value||typeof value.getAccessToken!=='function'||typeof value.onSessionChanged!=='function')return;
  return {getAccessToken:value.getAccessToken.bind(value),onSessionChanged:value.onSessionChanged.bind(value)};
}
function identity(data:any):PortalIdentity {
  const fields = data && Object.keys(data).sort().join(',');
  const hasAccess = fields === 'capabilities,expiresAt,pages,principalId,roles,tenantId';
  if(!data||typeof data!=='object'||Array.isArray(data)||(!hasAccess && fields!=='expiresAt,principalId,roles,tenantId')
    ||![data.tenantId,data.principalId].every(x=>typeof x==='string'&&x.trim())
    ||!Array.isArray(data.roles)||!data.roles.every((x:unknown)=>typeof x==='string'&&x.trim())
    ||typeof data.expiresAt!=='string'||!/^\d{4}-\d\d-\d\dT.*(?:Z|[+-]\d\d:\d\d)$/.test(data.expiresAt)
    ||!Number.isFinite(Date.parse(data.expiresAt))||Date.parse(data.expiresAt)<=Date.now())
    throw Error('门户会话响应无效或已到期，请重新连接');
  if (hasAccess && (!Array.isArray(data.capabilities) || !Array.isArray(data.pages)
    || !data.capabilities.every((value: unknown) => typeof value === 'string' && /^[a-z][a-z0-9]*(\.[a-z][a-z0-9]*)+$/.test(value))
    || !data.pages.every((value: unknown) => typeof value === 'string' && value.startsWith('/') && !value.startsWith('//')))) {
    throw Error('门户会话权限字段无效，请重新连接');
  }
  return {tenantId:data.tenantId,principalId:data.principalId,roles:[...data.roles],expiresAt:data.expiresAt,
    ...(hasAccess ? { capabilities: [...data.capabilities], pages: [...data.pages] } : {})};
}
function devIdentity(data:any):PortalIdentity {
  const user=data?.user,expiresIn=Number(data?.expiresIn);
  if(!user||typeof user!=='object'||Array.isArray(user)
    ||typeof user.tenantId!=='string'||typeof user.principalId!=='string'||!Array.isArray(user.roles))
    throw Error('开发登录响应缺少身份字段，请确认网关为支持本地开发身份的版本');
  if(!Number.isFinite(expiresIn)||expiresIn<=0)
    throw Error('开发登录响应缺少有效期，请确认网关为支持本地开发身份的版本');
  // The roles here only drive UI visibility. Every request is still verified
  // against the signed token's Actor by the gateway and downstream services.
  return identity({tenantId:user.tenantId,principalId:user.principalId,roles:user.roles,
    expiresAt:new Date(Date.now()+expiresIn*1000).toISOString()});
}
const browserRecheckLeadMs = 15_000;
const browserRetryMs = 3_000;

function accessKey(session: PortalIdentity): string {
  return JSON.stringify([
    session.tenantId, session.principalId, [...session.roles].sort(),
    session.capabilities?.slice().sort(), session.pages?.slice().sort(),
  ]);
}

export function createPortalSession(auth:ReturnType<typeof useAuth>,provider:PortalTokenProvider|undefined,options:{
  mode:'portal'|'dev';transport?:typeof fetch;renewBrowserSession?:boolean;
}) {
  type Snapshot = ReturnType<typeof auth.snapshot>;
  let renewal: ReturnType<typeof setTimeout> | undefined;
  let disposed=false,paused=false,subscribing=false,subscriptionEpoch=0,unsubscribe:(()=>void)|undefined;
  function dropSubscription(){
    // Invalidate queued callbacks before invoking an external cleanup which may
    // itself synchronously notify the listener.
    subscriptionEpoch++;
    const cleanup=unsubscribe;unsubscribe=undefined;
    try{cleanup?.();}catch{/* A failed host cleanup must not revive its old callback. */}
  }
  const stopWatching=watch(()=>auth.connection,state=>{
    if (state !== 'authenticated') clearTimeout(renewal);
    if(['signed-out','unauthenticated','expired'].includes(state)){paused=true;dropSubscription();}
  },{flush:'sync',immediate:true});
  function ensureSubscription(){
    if(options.mode!=='portal'||!provider||unsubscribe||subscribing)return;
    const epoch=++subscriptionEpoch;let ready=false;
    subscribing=true;
    try{
      const cleanup=provider.onSessionChanged(()=>{
        if(!ready||disposed||paused||epoch!==subscriptionEpoch||!['connecting','authenticated'].includes(auth.connection))return;
        void reconnect(false);
      });
      if(typeof cleanup!=='function')throw Error('门户会话订阅无效');
      if(disposed||paused||epoch!==subscriptionEpoch){try{cleanup();}catch{}return;}
      unsubscribe=cleanup;
      // Ignore only synchronous registration notifications: this same manual
      // connection fetches the latest token immediately after registration.
      ready=true;
    }catch(error){subscriptionEpoch++;throw error;}
    finally{subscribing=false;}
  }
  async function readSession(token: string, scope: SessionScope): Promise<PortalIdentity> {
    return identity(await createApi(() => token, options.transport, undefined, scope)('/auth/session'));
  }
  function scheduleRenewal(scope: Snapshot, token: string, session: PortalIdentity) {
    if (!options.renewBrowserSession || options.mode !== 'portal') return;
    clearTimeout(renewal);
    const delay = Date.parse(session.expiresAt) - Date.now() - browserRecheckLeadMs;
    if (delay > 0) renewal = setTimeout(() => void renew(scope, token), delay);
  }
  async function renew(scope: Snapshot, originalToken: string, retried = false) {
    if (!scope.current() || !provider) return;
    const previous: PortalIdentity = auth.user;
    try {
      const token = await provider.getAccessToken();
      checkScope(scope);
      if (token !== originalToken) {
        await reconnect(true);
        return;
      }
      const session = await readSession(token, scope);
      checkScope(scope);
      if (accessKey(previous) !== accessKey(session)) {
        auth.invalidate(scope.generation, 'connecting', '正在更新工作台权限…');
        scope = auth.snapshot();
      }
      // A fresh online check can renew the read grant, never extend the cookie or login ticket.
      if (auth.install(scope.generation, token, session) && session.expiresAt !== previous.expiresAt) {
        scheduleRenewal(scope, token, session);
      }
    } catch (error) {
      if (!scope.current()) return;
      const status = (error as { status?: number } | null)?.status;
      if (status === 401 || status === 403) {
        auth.invalidate(scope.generation, status === 401 ? 'unauthenticated' : 'forbidden',
          status === 401 ? '会话已失效，请重新登录' : '当前账号无权访问工作台，请联系管理员');
      } else if (!retried && Date.parse(previous.expiresAt) - Date.now() > browserRetryMs) {
        renewal = setTimeout(() => void renew(scope, originalToken, true), browserRetryMs);
      }
    }
  }
  async function reconnect(manual:boolean) {
    if(disposed||(!manual&&(paused||!['connecting','authenticated'].includes(auth.connection))))return;
    if(manual)paused=false;
    auth.invalidate(auth.generation,'connecting','正在连接门户会话…');
    const scope=auth.snapshot();
    try {
      if(options.mode==='portal'&&!provider){auth.connection='missing';auth.notice='请从门户打开工作台';return;}
      ensureSubscription();
      if(disposed||paused)return;
      checkScope(scope);
      let token:string;
      let asserted:PortalIdentity|undefined;
      if(options.mode==='dev') {
        // An explicit build/start choice, never a fallback from portal failure.
        const r=await (options.transport??fetch)('/auth/dev-token',{method:'POST',credentials:'omit',signal:scope.signal});
        checkScope(scope);const e=await r.json();checkScope(scope);
        if(!r.ok||e.code!=='OK')throw Object.assign(Error(e.message||'开发登录失败'),{status:r.status});
        token=e.data?.accessToken??e.data?.token??e.data;
        // Dev mode has no IAM session endpoint. The token endpoint already
        // returns the signed local identity; authorization still uses the JWT.
        asserted=devIdentity(e.data);
      } else token=await provider!.getAccessToken();
      checkScope(scope);
      if(typeof token!=='string'||!token.trim())throw Error('门户未提供有效访问票据，请重新连接');
      const session = asserted ?? await readSession(token, scope);
      checkScope(scope);
      if (auth.install(scope.generation, token, session)) scheduleRenewal(scope, token, session);
    } catch(e:any) {
      if(!scope.current()||disposed||e.name==='AbortError')return;
      auth.connection=e.status===401?'unauthenticated':e.status===403?'forbidden':e.status===503?'unavailable':'error';
      auth.notice=e.status===401?'会话已失效，请重新连接':e.status===403?'当前账号无权访问工作台，请联系管理员':e.status===503?'会话暂不可用，请稍后手动重试':e.message||'门户连接失败，请重新连接';
    }
  }
  /**
   * U18 统一登录门户兜底（台账 v1.214）：门户身份缺失（connection==='missing'）时的本机登录。
   * 凭据校验走网关 /auth/login（门户接口不可达时按 gateway.account_mapping 数据库映射鉴权，
   * 平台不保存门户用户口令）；成功即 install 平台票据，进入工作台。返回 true=已登录。
   */
  async function loginPassword(username: string, password: string): Promise<boolean> {
    auth.invalidate(auth.generation, 'connecting', '正在登录…');
    const scope = auth.snapshot();
    try {
      const r = await (options.transport ?? fetch)('/auth/login', {
        method: 'POST', credentials: 'omit', signal: scope.signal,
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ username, password }),
      });
      checkScope(scope);
      const e = await r.json().catch(() => ({}));
      checkScope(scope);
      if (!r.ok || e.code !== 'OK')
        throw Object.assign(Error(e.userMessage || e.message || '登录失败，请检查账号与密码'), { status: r.status });
      const token = e.data?.accessToken ?? e.data?.token ?? e.data;
      if (typeof token !== 'string' || !token.trim()) throw Error('登录响应缺少访问票据');
      const session = devIdentity(e.data);
      auth.install(scope.generation, token, session);
      return true;
    } catch (error: any) {
      if (!scope.current() || error.name === 'AbortError') return false;
      auth.connection = error.status === 401 ? 'unauthenticated' : 'error';
      auth.notice = error.message || '登录失败，请稍后重试';
      return false;
    }
  }
  return {connect:()=>reconnect(true),loginPassword,dispose(){
    if(disposed)return;
    disposed=true;paused=true;clearTimeout(renewal);stopWatching();dropSubscription();
    auth.invalidate(auth.generation,'signed-out','已退出，请重新连接');
  }};
}
