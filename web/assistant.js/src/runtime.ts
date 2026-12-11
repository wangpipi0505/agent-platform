import { publicAnswerText, renderAssistantAnswer } from "../../shared/answer-html";
import { verifiedReplay } from "../../shared/history-query";
import { enterSends, requestForTurn, historyTitle, type PendingTurn } from "./turn-state";
import { closeFocusedDetails, containAssistantTab, sizeComposer, watchComposer } from "../../shared/assistant-desktop";
import {renderAuthority,renderToolReceipts} from './authority';
import {readRunAuthority,emptyAuthority} from '../../shared/server-authority';
import {
  outputText,
  outputWarning,
  finalAnswer,
} from "../../shared/content";
import { streamEvents, terminal } from "../../debug-panel/events";
import { decodeRunStatus, record, eventText } from "../../shared/run-protocol";
import { mountTokenMeter } from "../../shared/session-token-meter";
import { observeRun } from "../../shared/run-observer";
import { actionPlanView, decisionPayload } from "../../shared/approval";
import { downloadArtifact } from "../../shared/artifact";
import { watchSessionVersion } from "../../shared/session-versions";
import { version as sdkVersion } from "../package.json";
import { restoreSession, sessionConfigReleaseId } from "../../shared/session";
import {
  requireApplicationType,
  declaredSchema,
  renderDeclaredInputs,
  collectInputs,
  renderExperience,
  renderExperienceFallback,
  validatePageContext,
  experienceProjection,
} from "./experience";
import { bubble, confirmBar, prependWarning } from "./widget";
import { publishSession } from "./host-events";
import type {
  HostEventBridge,
  HostEventStatus,
} from "../../shared/assistant-host-events";
import type {
  AssistantEvent,
  AssistantEventPayload,
  AssistantOpenOptions,
  AssistantOptions,
  AssistantThemeController,
  ExtraInput,
  PageContext,
  Widget,
} from "./types";

type Emit = <E extends AssistantEvent>(
  event: E,
  payload: AssistantEventPayload[E],
) => void;

function hostStatusOf(status: unknown): HostEventStatus {
  switch (status) {
    case "SUCCEEDED":
    case "SUCCESS":
    case "COMPLETED":
    case "FINISHED":
      return "SUCCEEDED";
    case "FAILED":
      return "FAILED";
    case "CANCELLED":
      return "CANCELLED";
    default:
      return "UNKNOWN";
  }
}

function hostFileRefs(result: any) {
  const refs = result?.fileRefs ?? result?.output?.fileRefs ?? [];
  if (!Array.isArray(refs)) return [];
  return refs
    .filter(
      (f: any) =>
        Number.isInteger(f?.artifactId) &&
        f.artifactId > 0 &&
        typeof f?.name === "string" &&
        f.name,
    )
    .slice(0, 16)
    .map((f: any) => ({
      artifactId: f.artifactId as number,
      name: String(f.name).slice(0, 256),
      ...(Number.isInteger(f.sizeBytes) && f.sizeBytes >= 0
        ? { sizeBytes: f.sizeBytes as number }
        : {}),
    }));
}

function hostRecordRefs(result: any) {
  const refs = result?.businessRecordRefs;
  if (!Array.isArray(refs)) return [];
  return refs
    .filter(
      (r: any) =>
        typeof r?.source === "string" &&
        r.source &&
        typeof r?.recordId === "string" &&
        r.recordId,
    )
    .slice(0, 16)
    .map((r: any) => ({
      source: String(r.source).slice(0, 64),
      recordId: String(r.recordId).slice(0, 128),
    }));
}

/**
 * Session and run orchestration. Shared modules keep the protocol, approval,
 * artifact and observer state machines; this layer only wires them to the
 * widget, the host ticket callback and the validated page context.
 */
export function createRuntime(
  options: AssistantOptions,
  experienceUrl: string,
  widget: Widget,
  initialSessionId: string,
  emit: Emit,
  hostEvents?: HostEventBridge,
  theme?: AssistantThemeController,
) {
  const environment = options.environment;
  const freshTicket = () => environment === undefined ? options.ticket() : options.ticket({environment});
  let controller: AbortController | undefined;
  let running = false;
  let destroyed = false;
  let sessionId = initialSessionId;
  let declaration: any;
  let loadingDeclaration: Promise<void> | undefined;
  const lifetime = new AbortController();
  const on = { signal: lifetime.signal };
  const el = <T extends HTMLElement=HTMLElement>(key: string) => widget.root.querySelector<T>(key)!;
  const meterHost = el(".token-meter-host");
  const meter = mountTokenMeter(meterHost, (path, signal) => call(path, undefined, signal));
  function syncMeter() {
    const visible = !destroyed && widget.drawer.style.display !== "none" && declaration?.type === "CHAT";
    meterHost.hidden = !visible;
    if (visible) meter.select(options.appCode, sessionId, running);
    else meter.stop();
  }
  const historyPane=el(".history-pane"), latest=el<HTMLButtonElement>(".latest");
  const conversation = el(".conversation");
  const stopSizing = watchComposer(widget.input);
  widget.input.addEventListener("input", () => sizeComposer(widget.input), on);
  let follow=true, restoring: Promise<void>|undefined, previousFocus: HTMLElement|null=null;
  let selecting=false, historyRead=0, pending: PendingTurn|undefined;
  const refreshPosition=()=>{ if(follow) widget.log.scrollTop=widget.log.scrollHeight; };
  const nearBottom=()=>widget.log.scrollHeight-widget.log.scrollTop-widget.log.clientHeight<64;
  widget.log.addEventListener("scroll",()=>{follow=nearBottom();latest.hidden=follow;},on);
  latest.addEventListener("click",()=>{follow=true;refreshPosition();latest.hidden=true;},on);
  const sizeWatch = new ResizeObserver(refreshPosition);
  function watchAnswer(node:HTMLElement){sizeWatch.observe(node);refreshPosition();}
  function detailText(e:any, fallback:string) {
    if(e?.status===401 || e?.status===403) return "当前登录未获授权，请重新登录或联系管理员。";
    if(e?.status===503 || /503|fetch|network|ticket|出票|换票/i.test(e?.message??""))return "暂时无法连接助手，请检查连接或联系管理员。";
    return publicAnswerText(String(e?.message||fallback)).slice(0,320);
  }
  let hydrated = false;
  let experienceLoaded = false;
  let experienceLoading: Promise<void> | undefined;
  let experienceConfig = "";
  let frozenExperience:any, appliedDescription:any=null;
  const knownTools = new Set<string>();
  function displayTools(run?: any): string[] {
    const calls = run?.diagnostics?.toolCalls;
    if (Array.isArray(calls)) {
      for (const call of calls) if (typeof call?.skillCode === "string") knownTools.add(call.skillCode);
    }
    const capabilities = appliedDescription?.capabilities;
    if (Array.isArray(capabilities)) {
      for (const item of capabilities) if (typeof item?.code === "string") knownTools.add(item.code);
    }
    return [...knownTools];
  }
  const drafts=new Map<string,string>();
  let pageContext: PageContext = options.context
    ? validatePageContext(options.context)
    : {};
  const extraInputs = new Map<string, ExtraInput>();

  // INT-06：宿主只能“提议”配置版本；会话实际使用的版本一律以服务端返回值为准。
  // 提议入口：init 选项（JS 宿主）或页面 URL 的 configReleaseId；两者都不决定可用性。
  let useCurrentBinding = false;
  const configProposal = (): string => {
    if (useCurrentBinding) return experienceConfig;
    const explicit = (options as AssistantOptions & { configReleaseId?: unknown })
      .configReleaseId;
    if (typeof explicit === "string" && explicit.trim()) return explicit.trim();
    return (
      new URLSearchParams(location.search).get("configReleaseId") || experienceConfig
    ).trim();
  };
  let sessionConfig = "";
  let stopVersionCheck: (() => void) | undefined;
  let fixedVersion: any;
  const versionNotice = document.createElement("button");
  versionNotice.type = "button";
  versionNotice.className = "session-note";
  versionNotice.textContent = "新建会话使用当前版";
  versionNotice.hidden = true;
  widget.log.before(versionNotice);
  versionNotice.addEventListener("click", () => {
    if (running || selecting || restoring) return;
    useCurrentBinding = true;
    void select("");
  }, on);
  const checkVersion = () => {
    stopVersionCheck?.();
    versionNotice.hidden = true;
    if (fixedVersion) stopVersionCheck = watchSessionVersion(fixedVersion,
      (path, signal) => call(path, undefined, signal), () => !destroyed && widget.drawer.style.display !== "none",
      different => { versionNotice.hidden = !different; });
  };
  const adoptServerConfig = (session: any, notify: boolean) => {
    sessionConfig = sessionConfigReleaseId(session);
    frozenExperience = session?.experience;
    fixedVersion = session;
    checkVersion();
    if (notify) {
      experienceLoaded = false;
      const proposed = configProposal();
      if (proposed && sessionConfig && proposed !== sessionConfig) {
        const note = document.createElement("p");
        note.className = "session-note";
        note.textContent = "本会话继续使用创建时的配置版本。";
        widget.log.append(note);
      }
    }
  };

  /** Shared authorized request helper; HTTP status stays authoritative. */
  async function call(
    path: string,
    body?: any,
    signal?: AbortSignal,
    decoder?: (text: string) => any,
  ) {
    signal?.throwIfAborted();
    const token = await freshTicket();
    signal?.throwIfAborted();
    if (destroyed) throw new DOMException("观察已停止", "AbortError");
    const r = await fetch(options.endpoint + path, {
      method: body ? "POST" : "GET",
      signal,
      headers: {
        Authorization: "Bearer " + token,
        "Content-Type": "application/json",
      },
      ...(body ? { body: JSON.stringify(body) } : {}),
    });
    signal?.throwIfAborted();
    // HTTP status remains authoritative even when a gateway returns no JSON.
    let e;
    try {
      e = decoder && r.ok ? decoder(await r.text()) : await r.json();
    } catch (error: any) {
      signal?.throwIfAborted();
      if (error?.code) throw error;
      e = { message: `服务返回不可读响应 (${r.status})` };
    }
    signal?.throwIfAborted();
    if (!r.ok || e?.code !== "OK")
      throw Object.assign(Error(e?.message || `请求失败 (${r.status})`), {
        status: r.status,
        code: e?.code,
      });
    return e.data;
  }

  function useComposer(text: string) {
    widget.input.value = text;
    sizeComposer(widget.input);
    widget.input.focus();
  }

  function loadExperience(): Promise<void> {
    if (experienceLoaded) return Promise.resolve();
    return experienceLoading ??= readExperience().finally(() => { experienceLoading = undefined; });
  }
  /** 本应用/固定配置才可呈现；授权失败不能记作已加载成功，允许重新出票后再打开。 */
  async function readExperience() {
    try {
      if(sessionId && hydrated && !sessionConfig){defaultVerified=true;appliedDescription=null;theme?.applyExperienceFallback(null,declaration?.name);renderExperienceFallback(widget);experienceLoaded=true;return;}
      if(frozenExperience && sessionConfig) {
        const projection=experienceProjection(200,{code:"OK",data:frozenExperience},options.appCode,sessionConfig);
        if(projection){appliedDescription=projection.description;renderExperience(widget,projection.description,useComposer);theme?.applyExperienceFallback(projection.description);experienceLoaded=true;return;}
      }
      const token = await freshTicket();
      if (destroyed) return;
      const response = await fetch(
        options.endpoint + experienceUrl,
        { headers: { Authorization: "Bearer " + token } },
      );
      const envelope: any = await response.json().catch(() => null);
      const projection = experienceProjection(response.status, envelope, options.appCode, sessionConfig || configProposal());
      if (!projection) {
        defaultVerified = response.status === 409 && envelope?.code === "CONFIG_RELEASE_NOT_ACTIVE";
        appliedDescription=null;theme?.applyExperienceFallback(null,declaration?.name);
        renderExperienceFallback(widget);
        experienceLoaded = true;
        return;
      }
      if (destroyed) return;
      appliedDescription=projection.description;
      experienceConfig = projection.configReleaseId;
      renderExperience(widget, projection.description, useComposer);
      // U13 文案回退（INT-03）：theme 未传 headerTitle 时抽屉标题采用体验描述
      // 标题；theme 未传（整体缺省）则保持历史行为不变（向后兼容判据）。
      theme?.applyExperienceFallback(projection.description);
      experienceLoaded = true;
    } catch (failure) {
      appliedDescription=null;theme?.applyExperienceFallback(null,declaration?.name);
      renderExperienceFallback(widget);
      widget.error.textContent = detailText(failure,"体验读取失败，请重试");
    }
  }

  function editQuestion(element: HTMLElement, question: string) {
    if (!question.trim()) return;
    const button=document.createElement("button");
    button.type="button"; button.textContent="编辑提问";
    button.onclick=()=>{ if (!running && !selecting) useComposer(publicAnswerText(question)); };
    element.append(button);
  }

  function showReplay(element: HTMLElement, snapshot: unknown, run: string, question: string) {
    if (!question.trim() || !verifiedReplay(snapshot,sessionId,run) || element.querySelector(".history-requery")) return;
    const sourceSession=sessionId;
    const button=document.createElement("button");
    button.type="button"; button.className="history-requery"; button.textContent="重新查询";
    button.onclick=()=>{ if (sessionId===sourceSession) void send(run,question); };
    element.append(button);
  }

  function visibleRunOutput(snapshot: {status?: string; output?: unknown; error?: unknown}) {
    if (snapshot.status === "FAILED" || snapshot.status === "CANCELLED") {
      const message = record(snapshot.error)?.message;
      return typeof message === "string" && message.trim() ? message
        : snapshot.status === "FAILED" ? "本轮未完成，请检查问题后重试。" : "本轮已取消。";
    }
    return snapshot.output;
  }

  async function appendHistory(
    request: (path: string) => Promise<any>,
    runPublicId: string,
    before?: HTMLElement,
  ) {
    const old = await request(
      "/v1/runs/" + encodeURIComponent(runPublicId),
    );
    const question=String(old.inputs?.message ?? "");
    const user=bubble(widget,publicAnswerText(question),"user");
    editQuestion(user,question);
    const element=bubble(widget,"");
    const content=document.createElement("div");element.append(content);
    renderAssistantAnswer(content, outputText(visibleRunOutput(old) ?? "暂未收到最终回复"), {technicalNames:displayTools(old)});
    widget.experience.hidden=true;
    if(before){widget.log.insertBefore(user,before);widget.log.insertBefore(element,before);}
    watchAnswer(element);
    try{const semantic=await request('/v1/runs/'+encodeURIComponent(runPublicId)+'/semantic-results');
      if(!destroyed)renderAuthority(element,readRunAuthority(runPublicId,old,semantic));
    }catch(failure){const view=emptyAuthority();view.error=failure instanceof Error?failure.message:'语义回执读取失败';if(!destroyed)renderAuthority(element,view);}
    const warning = outputWarning(old.output);
    if (warning) prependWarning(element, warning);
    renderToolReceipts(element,old.toolReceipts,old.previousQueryAt);
    showReplay(element,old,runPublicId,question);
    addDownloads(element,old,runPublicId);
  }

  async function hydrate() {
    if (!sessionId || hydrated) return;
    if(restoring) return restoring;
    restoring=doHydrate().finally(()=>{restoring=undefined;}); return restoring;
  }
  async function doHydrate(){
    widget.send.disabled = true;
    try {
      const request = (path: string) => call(path);
      const restored = await restoreSession(
        request,
        options.appCode,
        sessionId,
      );
      declaration = restored.declaration;
      for (const turn of restored.session.turns || [])
        await appendHistory(request, turn.run_public_id);
      adoptServerConfig(restored.session, true);
      hydrated = true;
      emit("session", { sessionId, appCode: options.appCode });
    } catch (e: any) {
      widget.error.textContent = detailText(e,"恢复对话失败");
      hostEvents?.emit("error", {
        error: {
          code: "ASSISTANT_RESTORE_FAILED",
          message: String(e?.message ?? "恢复会话失败").slice(0, 512),
          retryable: true,
        },
      });
    } finally {
      widget.send.disabled = running || destroyed;
    }
  }

  let reportedVersion = "";
  let defaultVerified = false;
  function reportAppliedVersion() {
    if (!experienceLoaded || !declaration?.versionNo || declaration.appCode !== options.appCode) return;
    const ref = appliedDescription?.configReleaseRef;
    if ((!ref && !defaultVerified) || (sessionConfig && !ref) || (ref && (!ref.digest || !ref.configReleaseId ||
        appliedDescription.appVersion !== declaration.versionNo))) return;
    const report = {sdkVersion, appVersion: declaration.versionNo,
      ...(ref ? {configReleaseId: ref.configReleaseId, digest: ref.digest} : {})};
    const signature = JSON.stringify(report);
    if (signature === reportedVersion) return;
    reportedVersion = signature;
    void call("/v1/apps/" + encodeURIComponent(options.appCode) + "/host-reports", report, lifetime.signal)
      .catch(() => { if (reportedVersion === signature) reportedVersion = ""; });
  }

  // 打开时展示附加字段，快速发送与打开共用同一请求。恢复会话只采用服务端冻结的声明。
  async function prepareInputs() {
    if (!declaration && !sessionId) {
      loadingDeclaration ??= call("/v1/apps/" + encodeURIComponent(options.appCode) + "/input-schema")
        .then(value => { declaration = value; })
        .finally(() => { loadingDeclaration = undefined; });
      await loadingDeclaration;
    }
    if (destroyed || !declaration) return;
    requireApplicationType(declaration);
    syncMeter();
    if(!appliedDescription && declaration?.name)theme?.applyExperienceFallback(null,declaration.name);
    el(".history").hidden=declaration.type!=="CHAT";el(".new-chat").hidden=declaration.type!=="CHAT";
    renderDeclaredInputs(widget.input, declaredSchema(declaration), extraInputs);
  }

  async function send(replayOf?: string, historicalQuestion?:string) {
    const input = widget.input;
    const message = historicalQuestion ?? input.value;
    if (!message.trim() || running || destroyed || selecting || restoring) return;
    running = true;
    el<HTMLButtonElement>(".new-chat").disabled=histButton.disabled=true;
    widget.send.disabled = true;
    widget.error.textContent = "";
    widget.connection.textContent = "正在处理 ▍";
    widget.experience.hidden = true;
    const user = bubble(widget, publicAnswerText(message), "user");
    editQuestion(user,message);
    if (!replayOf) input.value = "";
    sizeComposer(input);
    const reply = bubble(widget, "");
    const content=document.createElement("div");reply.append(content);watchAnswer(reply);
    let text = "";
    let receivedFinal = false;
    let frame = 0;
    let runId = "";
    const applyFinal = (value: unknown) => {
      receivedFinal = true;
      cancelAnimationFrame(frame);
      frame = 0;
      const answer = finalAnswer(value);
      text = answer.text;
      renderAssistantAnswer(content,text,{technicalNames:displayTools()});
      reply.querySelector(".output-warning")?.remove();
      if (answer.warning) prependWarning(reply, publicAnswerText(answer.warning));
    };
    try {
      if (!sessionId) await loadExperience();
      if (!declaration && sessionId) {
        const restored = await restoreSession(call, options.appCode, sessionId);
        declaration = restored.declaration;
        for (const turn of restored.session.turns || [])
          await appendHistory(call, turn.run_public_id, user);
        adoptServerConfig(restored.session, true);
      }
      await prepareInputs();
      if (destroyed) return;
      const declared = declaredSchema(declaration);
      if (replayOf && (!sessionId || declaration.type!=="CHAT")) throw Error("当前会话无法重新查询");
      const inputs = replayOf ? {message} : collectInputs(
        declared,
        message,
        { ...pageContext },
        extraInputs,
      );
      if (declaration.type === "CHAT" && !sessionId) {
        const proposed = configProposal();
        const session = await call(
          "/v1/apps/" + encodeURIComponent(options.appCode) + "/sessions",
          proposed ? { configReleaseId: proposed } : {},
        );
        sessionId = session.sessionId;
        adoptServerConfig(session, false);
        hydrated = true;
        publishSession(sessionId,options.appCode,options.integrationId);
        emit("session", { sessionId, appCode: options.appCode });
      }
      let approvalPending = true;
      async function showApprovals(id: string) {
        try {
          const rows = await call(
            "/v1/runs/" + encodeURIComponent(id) + "/approvals",
          );
          if (destroyed || !approvalPending) return;
          // 其他确认人才能看到快照时，只提示等待，不向发起人暴露受限参数。
          if (!rows.length) {
            widget.connection.textContent = "正在等待有权限的确认人处理。";
            return;
          }
          if (widget.root.querySelector(".approval .confirm-bar")) return;
          widget.root.querySelectorAll(".approval").forEach((n) => n.remove());
          for (const row of rows) {
            hostEvents?.emit("approval-required", {
              runId: id,
              status: "WAITING_APPROVAL",
              structured: {
                nodeId: String(row.nodeInstanceId || row.nodeDefId || ""),
              },
            });
            const card = document.createElement("section");
            card.className = "bubble approval";
            const title = document.createElement("strong");
            const plan = actionPlanView(row);
            title.textContent = plan ? publicAnswerText(plan.summary) : "此操作需要确认";
            const snapshot = document.createElement("pre");
            snapshot.textContent = publicAnswerText(plan ? [plan.target && ("目标 "+plan.target),plan.diffText,plan.highRisk?"高风险操作":"",plan.twoPrincipalsRequired?"需要两位独立确认人":""].filter(Boolean).join("\n") : JSON.stringify(row.parameterSnapshot,null,2));
            const expiry = document.createElement("p");
            expiry.textContent =
              "截止时间：" + (row.expiresAt || "由服务端控制");
            card.append(title, expiry, snapshot);
            const decisions=new Map<boolean,string>();
            let submitting=false;
            for (const [approved, label] of [
              [true, "确认执行"],
              [false, "拒绝"],
            ] as const) {
              const button = document.createElement("button");
              button.textContent = label;
              button.onclick = async () => {
                // U11（卡面 §2.4）：原生 confirm 清零——Shadow DOM 内改轻量确认条
                // （后果说明+确认/取消，样式与 widget 同源；语义对齐 DangerConfirm）。
                const ok = await confirmBar(card, {
                  title: approved ? "确认执行" : "拒绝执行",
                  message: approved
                    ? "确认后运行将按上方参数快照继续执行；该动作不可撤销。"
                    : "拒绝后本次执行被终止；可在会话中补充说明后重新发起。",
                  confirmText: label,
                });
                if (!ok || submitting) return;
                submitting=true;
                card.querySelectorAll("button").forEach(b=>b.disabled=true);
                if(!decisions.has(approved))decisions.set(approved,crypto.randomUUID());
                try {
                  await call(
                    "/v1/runs/" +
                      encodeURIComponent(id) +
                      "/approvals/" +
                      encodeURIComponent(row.nodeInstanceId || row.nodeId) +
                      "/decision",
                    decisionPayload(row, approved, decisions.get(approved)!),
                  );
                  card.remove();
                } catch (e: any) {
                  widget.error.textContent = detailText(e,"请求失败，请重试");
                  submitting=false;card.querySelectorAll("button").forEach(b=>b.disabled=false);
                }
              };
              card.append(button);
            }
            widget.log.append(card);
          }
        } catch (e: any) {
          widget.error.textContent = detailText(e,"请求失败，请重试");
        }
      }
      // 轮次只沿用会话已固定的引用，不再携带提议；FLOW 运行则允许一次提议。
      pending=requestForTurn(pending,JSON.stringify([options.appCode,sessionId,configProposal(),replayOf]),inputs);
      const runBody: any = { inputs, requestId: pending.id, ...(replayOf ? {readOnlyReplayOf:replayOf} : {}) };
      // Opt in only for optional, untouched fields. The server selects the eligible
      // names from both frozen declarations, never from an arbitrary client field.
      if(!replayOf && declaration.type==="CHAT" && options.businessIntentMode!=="manual" && [...extraInputs.values()].some(({field,control})=>
        !field.required && field.type==="string" && control.value===""))runBody.assistantIntentMode="per-operation";
      const flowProposal = configProposal();
      if (declaration.type !== "CHAT" && flowProposal)
        runBody.configReleaseId = flowProposal;
      const run = await call(
        "/v1/apps/" +
          encodeURIComponent(options.appCode) +
          (declaration.type === "CHAT"
            ? "/sessions/" + encodeURIComponent(sessionId) + "/turns"
            : "/runs"),
        runBody,
      );
      if (destroyed) throw new DOMException("观察已停止", "AbortError");
      runId = run.runId;
      syncMeter();
      pending=undefined;
      hostEvents?.emit("run-started", {
        runId,
        ...(sessionId ? { sessionId } : {}),
        ...(sessionConfig ? { configReleaseId: sessionConfig } : {}),
        // 运行已受理，但业务效果仍以服务端最终事实为准。
        structured: { businessEffect: "UNKNOWN" },
      });
      controller = new AbortController();
      const signal = controller.signal;
      const result = await observeRun({
        signal,
        open: async (cursor, emitEvent) => {
          const token = await freshTicket();
          if (signal.aborted || destroyed)
            throw new DOMException("观察已停止", "AbortError");
          return streamEvents(
            options.endpoint +
              "/v1/runs/" +
              encodeURIComponent(run.runId) +
              "/events",
            () => token,
            cursor,
            emitEvent,
            signal,
          );
        },
        readStatus: async () => {
          const snapshot=await call('/v1/runs/'+encodeURIComponent(run.runId),undefined,signal,decodeRunStatus);
          if (!destroyed && !signal.aborted) displayTools(snapshot);
          let view=readRunAuthority(run.runId,snapshot,undefined);
          try { const semantic=await call('/v1/runs/'+encodeURIComponent(run.runId)+'/semantic-results',undefined,signal);
            view=readRunAuthority(run.runId,snapshot,semantic);
          } catch(failure) { view=emptyAuthority();view.error=failure instanceof Error?failure.message:'语义回执读取失败'; }
          if(!destroyed&&!signal.aborted)renderAuthority(reply,view);
          if(!destroyed && !signal.aborted) renderToolReceipts(reply,snapshot.toolReceipts,snapshot.previousQueryAt);
          return snapshot;
        },
        onConnection: (state) => {
          widget.connection.textContent =
            state === "reconnecting"
              ? "连接恢复中，正在核对运行状态；临时片段可能缺失。"
              : "连接已恢复；临时片段可能缺失，最终以完整结果为准。正在处理 ▍";
        },
        onEvent: (e) => {
          const data = record(e.data);
          if (e.type === "WAITING_APPROVAL") void showApprovals(run.runId);
          if ((e.type === "CHUNK" || e.type === "chunk") && !receivedFinal) {
            text += eventText(e.data) || "";
            if (!frame)
              frame = requestAnimationFrame(() => {
                renderAssistantAnswer(content,text,{streaming:true,technicalNames:displayTools()});
                frame = 0;
              });
          }
          if (e.type === "RUN_FINISHED" && data?.output !== undefined)
            applyFinal(data?.output);
        },
        onStatus: (snapshot) => {
          if (snapshot.status === "WAITING_APPROVAL")
            void showApprovals(run.runId);
          // Only a terminal snapshot is authoritative enough to stop accepting chunks.
          if (terminal(snapshot.status))
            applyFinal(visibleRunOutput(snapshot));
        },
      });
      approvalPending = false;
      widget.root.querySelectorAll(".approval").forEach((n) => n.remove());

      const status = hostStatusOf(result.status);
      const fileRefs = hostFileRefs(result);
      const recordRefs = hostRecordRefs(result);
      hostEvents?.result({
        runId,
        ...(sessionId ? { sessionId } : {}),
        ...(sessionConfig ? { configReleaseId: sessionConfig } : {}),
        status,
        structured: {
          // 消息/模型输出不是“业务已提交”的依据；业务效果只能由宿主按引用反查。
          businessEffect: "UNKNOWN",
          answer: text.slice(0, 2048),
        },
        ...(fileRefs.length ? { fileRefs } : {}),
        ...(recordRefs.length ? { businessRecordRefs: recordRefs } : {}),
      });
      if (result.status === "FAILED")
        widget.error.textContent =
          detailText(result.error,"本次处理失败，可以重新提问。");
      addDownloads(reply,result,runId);
      showReplay(reply,result,runId,message);
    } catch (e: any) {
      if (e.name !== "AbortError") {
        if (!runId) {
          user.remove();
          sizeWatch.unobserve(reply);reply.remove();
        }
        if(!replayOf && !runId && !input.value){input.value = message;sizeComposer(input);}
        widget.error.textContent = runId ? "消息已受理，暂时无法读取回复。" : detailText(e,"消息尚未确认受理，可重试。");
        if(runId) {
          const retry=document.createElement("button");retry.textContent="重新读取结果";
          retry.onclick=async()=>{retry.disabled=true;try{const r=await call("/v1/runs/"+encodeURIComponent(runId),undefined,undefined,decodeRunStatus);
            if(terminal(r.status)){applyFinal(visibleRunOutput(r)??"未取得回复");addDownloads(reply,r,runId);retry.remove();widget.error.textContent="";}
            else widget.error.textContent="仍在处理中，可稍后重新读取。";
          }catch(err){widget.error.textContent=detailText(err,"读取失败，请重试");}finally{retry.disabled=false;}};
          reply.append(retry);
        }
        hostEvents?.emit("error", {
          ...(runId ? { runId } : {}),
          error: {
            code:
              typeof e.code === "string" && e.code
                ? e.code.slice(0, 64)
                : "ASSISTANT_RUN_FAILED",
            message: String(e.message ?? "助手请求失败").slice(0, 512),
            retryable: false,
          },
        });
      }
    } finally {
      cancelAnimationFrame(frame);
      running = false;
      syncMeter();
      el<HTMLButtonElement>(".new-chat").disabled=histButton.disabled=false;
      widget.connection.textContent = "";
      widget.send.disabled = destroyed;
    }
  }

  function addDownloads(target:HTMLElement,result:any,id:string){
      for (const file of result.fileRefs || result.output?.fileRefs || []) {
        const button = document.createElement("button");
        button.textContent =
          "下载附件 · " + (publicAnswerText(file.summary || file.name || "文件"));
        button.onclick = async () => {
          button.disabled = true;
          try {
            await downloadArtifact(
              file,
              id,
              await freshTicket(),
              options.endpoint,
            );
          } catch (e: any) {
            widget.error.textContent = detailText(e,"附件下载失败");
          } finally {
            button.disabled = false;
          }
        };
        target.append(button);
      }
  }

  function open(openOptions?: AssistantOpenOptions) {
    if (destroyed) throw Error("助手已销毁，请重新初始化");
    if (openOptions?.pageContext !== undefined)
      pageContext = validatePageContext(openOptions.pageContext);
    if(widget.drawer.style.display==="none") previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    widget.drawer.style.display = "flex";
    checkVersion();
    syncMeter();
    sizeComposer(widget.input);
    widget.input.focus({preventScroll:true});
    emit("open", { pageContext: { ...pageContext }, appCode: options.appCode });
    hostEvents?.emit("opened", {
      ...(sessionId ? { sessionId } : {}),
      ...(sessionConfig ? { configReleaseId: sessionConfig } : {}),
      structured: { pageContext: { ...pageContext } },
    });
    void hydrate().then(async () => {
      if (destroyed) return;
      await Promise.all([loadExperience(), prepareInputs().catch((error) => {
        if (!destroyed) widget.error.textContent = detailText(error,"输入声明读取失败，请重试");
      })]);
      reportAppliedVersion();
      if(widget.log.querySelector(".bubble"))widget.experience.hidden=true;
    });
  }

  function close() {
    if (destroyed) return;
    widget.drawer.querySelectorAll("dialog[open]").forEach(node => (node as HTMLDialogElement).close());
    setExpanded(false);
    widget.drawer.style.display = "none";
    syncMeter();
    const target=previousFocus===widget.host?widget.ball:previousFocus;
    (target?.isConnected?target:widget.ball)?.focus({preventScroll:true});
    emit("close", { appCode: options.appCode });
    hostEvents?.emit("closed", {
      ...(sessionId ? { sessionId } : {}),
      ...(sessionConfig ? { configReleaseId: sessionConfig } : {}),
    });
  }

  const histButton=el<HTMLButtonElement>(".history"), search=el<HTMLInputElement>(".history-search"), historyMore=el<HTMLButtonElement>(".history-more");
  const expand = el<HTMLButtonElement>(".expand");
  histButton.setAttribute("aria-controls",historyPane.id);
  histButton.setAttribute("aria-expanded","false");
  let rows:{id:string,title:string}[]=[],cursor="";
  let historyRequest: AbortController | undefined;
  function setHistory(visible:boolean) {
    historyPane.hidden = !visible;
    histButton.setAttribute("aria-expanded",String(visible));
    const expanded = widget.drawer.classList.contains("expanded");
    conversation.inert = visible && !expanded;
    el(".history-back").textContent = expanded ? "收起历史" : "返回对话";
  }
  function back() {
    historyRequest?.abort(); historyRead++; setHistory(false);
  }
  function setExpanded(expanded:boolean) {
    widget.drawer.classList.toggle("expanded",expanded);
    widget.drawer.setAttribute("role",expanded ? "dialog" : "region");
    if (expanded) widget.drawer.setAttribute("aria-modal","true");
    else widget.drawer.removeAttribute("aria-modal");
    expand.setAttribute("aria-pressed",String(expanded));
    expand.title = expanded ? "收起阅读" : "展开阅读";
    expand.setAttribute("aria-label",expand.title);
    if (expanded && declaration?.type === "CHAT") {
      if (historyPane.hidden) void historyPage(false,false);
      else setHistory(true);
    } else back();
  }
  function paintRows(){
    const list=el(".history-list");list.replaceChildren();
    const needle=search.value.trim().toLocaleLowerCase();
    for(const row of rows.filter(r=>!needle||r.title.toLocaleLowerCase().includes(needle))){
      const b=document.createElement("button");b.textContent=row.title;b.type="button";
      b.dataset.session=row.id;
      if(row.id===sessionId)b.setAttribute("aria-current","true");
      b.onclick=()=>void select(row.id);list.append(b);
    }
    if(!list.childElementCount)list.textContent=needle?"没有匹配的对话。":"还没有历史对话。";
  }
  async function historyPage(more=false,focus=true){
    setHistory(true);
    if(focus && !more) search.focus();
    historyRequest?.abort();historyRequest = new AbortController();
    const rev=++historyRead;historyMore.disabled=true;
    if(!more){cursor="";rows=[];search.value="";el(".history-list").textContent="正在读取…";historyMore.hidden=true;}
    try{
      const params=new URLSearchParams({mine:"true",limit:"30"});if(cursor)params.set("before",cursor);
      const page=await call("/v1/apps/"+encodeURIComponent(options.appCode)+"/sessions?"+params,undefined,historyRequest.signal);
      if(rev!==historyRead||destroyed)return;
      const batch=Array.isArray(page)?page:page?.sessions;
      for(const row of Array.isArray(batch)?batch:[]){
        const id=row.sessionId??row.session_id;if(typeof id!=="string" || rows.some(r=>r.id===id))continue;
        rows.push({id,title:historyTitle(publicAnswerText(String(row.title??row.firstUserMessage??"")),rows.length+1)});
      }
      cursor=typeof page?.nextBefore==="string"?page.nextBefore:"";historyMore.hidden=!cursor;paintRows();
    }catch(e){if(rev===historyRead)el(".history-list").textContent=detailText(e,"读取对话失败，请重新打开历史。");}
    finally{if(rev===historyRead)historyMore.disabled=false;}
  }
  async function select(id:string){
    if(running||selecting||restoring)return;
    const sideBySide = widget.drawer.classList.contains("expanded") && !historyPane.hidden;
    if (!sideBySide) back();
    if (id && id === sessionId) { if (!sideBySide) widget.log.focus(); return; }
    selecting=true;widget.send.disabled=true;histButton.disabled=true;el<HTMLButtonElement>(".new-chat").disabled=true;
    try{
      await Promise.allSettled([loadingDeclaration,experienceLoading]);
      if(destroyed)return;
      // Verify ownership and the pinned schema before replacing the on-screen conversation.
      const selected=id?await restoreSession(call,options.appCode,id):null;
      if(destroyed)return;
      sizeWatch.disconnect();widget.log.replaceChildren(widget.experience);widget.experience.hidden=false;
      if(widget.input.value) drafts.set(sessionId,widget.input.value);else drafts.delete(sessionId);
      widget.error.textContent="";widget.connection.textContent="";widget.input.value=id===sessionId?"":drafts.get(id)??"";
      sizeComposer(widget.input);
      el(".fields div").replaceChildren();el<HTMLDetailsElement>(".fields").hidden=true;extraInputs.clear();
      hydrated=false;experienceLoaded=false;experienceConfig="";sessionConfig="";frozenExperience=undefined;
      knownTools.clear();
      defaultVerified=false;fixedVersion=undefined;checkVersion();
      declaration=selected?.declaration;pending=undefined;appliedDescription=null;theme?.applyExperienceFallback(null);
      renderExperienceFallback(widget);sessionId=id;publishSession(id,options.appCode,options.integrationId);follow=true;latest.hidden=true;
      syncMeter();
      if(selected){
        useCurrentBinding = false;
        adoptServerConfig(selected.session,false);
        for(const turn of selected.session.turns||[])await appendHistory(call,turn.run_public_id);
        hydrated=true;emit("session",{sessionId,appCode:options.appCode});
      }
      await Promise.all([loadExperience(),prepareInputs()]);
      reportAppliedVersion();
      if(widget.log.querySelector(".bubble"))widget.experience.hidden=true;
    }catch(e){widget.error.textContent=detailText(e,"无法打开这段对话，请重试");}
    finally{
      selecting=false;histButton.disabled=false;el<HTMLButtonElement>(".new-chat").disabled=false;widget.send.disabled=destroyed;
      if (sideBySide) {
        const buttons = Array.from(el(".history-list").querySelectorAll("button"));
        for (const button of buttons) button.removeAttribute("aria-current");
        const current = buttons.find(button => button.dataset.session === sessionId);
        current?.setAttribute("aria-current","true");
      }
      if (!destroyed && widget.drawer.style.display !== "none" && (!id || !sideBySide))
        (id ? widget.log : widget.input).focus({preventScroll:true});
    }
  }
  widget.input.addEventListener("keydown",e=>{if(enterSends(e)){e.preventDefault();void send();}},on);
  widget.drawer.addEventListener("keydown",e=>{
    if(e.isComposing || e.keyCode===229 || widget.root.querySelector("dialog[open]"))return;
    const expanded = widget.drawer.classList.contains("expanded");
    if(expanded) containAssistantTab(e,widget.drawer);
    if(e.key!=="Escape")return;
    e.preventDefault();e.stopPropagation();
    if(closeFocusedDetails(e))return;
    else if(!historyPane.hidden){back();histButton.focus();}
    else if(expanded){setExpanded(false);expand.focus();}
    else close();
  },on);
  histButton.addEventListener("click",()=>historyPane.hidden?void historyPage():back(),on);
  el(".history-back").addEventListener("click",()=>{back();histButton.focus();},on);search.addEventListener("input",paintRows,on);
  historyMore.addEventListener("click",()=>void historyPage(true),on);
  el(".new-chat").addEventListener("click",()=>{ useCurrentBinding=false; void select(""); },on);
  expand.addEventListener("click",()=>setExpanded(!widget.drawer.classList.contains("expanded")),on);
  function updateContext(context: PageContext) {
    if (destroyed) throw Error("助手已销毁，请重新初始化");
    pageContext = validatePageContext(context);
  }

  function destroy() {
    if (destroyed) return;
    widget.drawer.querySelectorAll("dialog[open]").forEach(node => (node as HTMLDialogElement).close());
    stopVersionCheck?.();
    destroyed = true;
    meter.stop();
    historyRequest?.abort();stopSizing();lifetime.abort();sizeWatch.disconnect();controller?.abort();
    extraInputs.clear();drafts.clear();
    emit("destroy", { appCode: options.appCode });
  }

  return { hydrate, send, open, close, updateContext, destroy };
}
