/** U12 内置构建助手（ap-build-assistant）入口与面板的纯逻辑（可单测）。
 *
 * 设计边界（执行卡 §2.2/§2.3）：
 * - 入口可见性 = agent.build 能力（iam capabilities 声明）或 BUILDER/EDITOR/ADMIN 角色
 *   （dev 兼容口径，与 shared/api.ts can('edit') 同一映射）；UI 可见性不是授权，
 *   服务端仍按应用 guard.roles=[BUILDER,ADMIN] 逐请求复核。
 * - 会话绑定当前主体：面板用当前登录票据创建会话（POST /admin/apps/{code}/sessions），
 *   写动作审批进入该主体租户的确认中心（发起人 ≠ 确认人由服务端角色门保证）。
 */

// 显式配置错误时不回退到其他应用，避免把问题发送给错误的助手。
export function assistantAppCode(configured?: string): string | null {
  const code = configured?.trim() || "ap-build-assistant";
  return /^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(code) ? code : null;
}

export interface BuildIdentity {
  roles?: readonly string[];
  capabilities?: readonly string[] | null;
}

/** 入口可见性：capabilities 声明存在时按 agent.build 判定；否则按角色兼容口径。 */
export function assistantEntryVisible(identity: BuildIdentity | null | undefined): boolean {
  if (!identity) return false;
  const capabilities = identity.capabilities;
  if (Array.isArray(capabilities) && capabilities.length > 0) return capabilities.includes("agent.build");
  const roles = identity.roles ?? [];
  return roles.includes("ADMIN") || roles.includes("BUILDER") || roles.includes("EDITOR");
}

/** 会话事件（engine GET /admin/apps/{code}/sessions/{id}/events 的 data 形状白名单投影）。 */
export interface AssistantEvent {
  seq?: number;
  occurredAt?: string;
  type: string;
  data?: {
    content?: string | Record<string, unknown>;
    callId?: string | number;
    name?: string;
    roles?: string[];
    status?: string;
    reason?: string;
    [key: string]: unknown;
  };
}

export interface AssistantToolCall {
  callId: string;
  name: string;
}

export interface AssistantTurnView {
  /** 助手最终回复（最新 assistant/message 正文）。 */
  reply: string;
  /** 本轮工具请求（编码展示用，来源标注）。 */
  toolCalls: AssistantToolCall[];
  /** 待审批提示（approval/asked 未决）；确认在确认中心由有权确认人处置。 */
  pendingApproval: { callId: string; roles: string[] } | null;
  /** 最近一次轮次失败原因（中文主文案；详情见运行详情）。 */
  error: string | null;
}

const str = (v: unknown): string => (typeof v === "string" ? v : v == null ? "" : String(v));

/** 折叠事件流 → 面板视图：最新回复、工具调用清单、未决审批、轮次错误。 */
export function foldAssistantEvents(events: AssistantEvent[]): AssistantTurnView {
  const view: AssistantTurnView = { reply: "", toolCalls: [], pendingApproval: null, error: null };
  const seen = new Set<string>();
  for (const event of events) {
    const data = event.data ?? {};
    if (event.type === "turn/start") {
      view.reply = "";
      view.toolCalls = [];
      view.pendingApproval = null;
      view.error = null;
      seen.clear();
    } else if (event.type === "assistant/message") {
      view.reply = str(data.content);
    } else if (event.type === "tool/call") {
      const callId = str(data.callId);
      if (callId && !seen.has(callId)) {
        seen.add(callId);
        view.toolCalls.push({ callId, name: str(data.name) });
      }
    } else if (event.type === "approval/asked") {
      view.pendingApproval = { callId: str(data.callId), roles: Array.isArray(data.roles) ? data.roles.map(str) : [] };
    } else if (event.type === "approval/decided") {
      view.pendingApproval = null;
    } else if (event.type === "turn/end") {
      view.pendingApproval = null;
      if (data.status && data.status !== "SUCCEEDED")
        view.error = data.reason === "error" ? "本轮执行失败，可在运行详情查看原因" : str(data.reason);
    }
  }
  return view;
}

/** 发起轮次的请求体（inputs 契约：message 必填 ≥2 字）。 */
export function turnRequest(message: string): { requestId: string; inputs: { message: string; intent: string } } {
  const text = message.trim();
  if (text.length < 2) throw new Error("请输入至少 2 个字的问题");
  // 同一请求重试复用轮次标识，审批只信任冻结输入，模型生成的意图描述不能替换它。
  const requestId = `u12-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
  return { requestId, inputs: { message: text, intent: requestId } };
}

/** 会话事件是否已达终态（最近一次 turn/start 之后有同轮次的 turn/end）。 */
export function turnSettled(events: AssistantEvent[]): boolean {
  let ended = false;
  let turn: number | null = null;
  for (const event of events) {
    if (event.type === "turn/start") {
      turn = Number(event.data?.turn ?? 0);
      ended = false; // 新轮次开始：回到未终结
    } else if (event.type === "turn/end" && turn !== null && Number(event.data?.turn ?? 0) === turn) {
      ended = true;
    }
  }
  return ended;
}

/** Map exact tool identifiers in prose to the names visible to this actor. */
export function businessAnswer(text: string, names: Record<string, string>): string {
  return text.replace(/[A-Za-z][A-Za-z0-9_.-]*/g, token => Object.hasOwn(names, token) ? names[token]! : token);
}

/** An empty completed reply is distinct from a pending approval, failure or interrupted stream. */
export function emptyReplyCompleted(events: AssistantEvent[], status?: string): boolean {
  if (status) return status === "SUCCEEDED";
  const last = events.at(-1);
  return last?.type === "turn/end" && (last.data?.status === "SUCCEEDED" || last.data?.reason === "completed");
}
