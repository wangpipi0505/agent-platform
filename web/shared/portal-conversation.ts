import { after, cursor, record, type RunEvent } from './run-protocol';
import { toolReceiptState } from './tool-receipt-state';

type Message = { seq: string; role: 'user' | 'assistant'; text: string; sources?: string[]; previousQueryAt?: string; runId?: string; fixedAccount?: boolean };
type Transcript = { cursor: string; messages: Message[]; failure: string; active: boolean; calls: Map<string,string>; technicalNames: Set<string> };
type OpenStream = (lastId: string, receive: (event: RunEvent) => void) => Promise<void>;

function message(seq: string, role: unknown, payload: unknown): Message | undefined {
  if (role !== 'user' && role !== 'assistant') return;
  const content = record(payload)?.content ?? payload;
  const text = typeof content === 'string' ? content : record(content)?.message ?? record(content)?.text;
  if (typeof text === 'string') {
    const at = record(payload)?.previousQueryAt;
    const runId = record(payload)?.runId;
    return {seq, role, text, ...(role === 'assistant' && typeof at === 'string' ? {previousQueryAt:at} : {}),
      ...(role === 'assistant' && record(payload)?.confirmationAccountScope === 'FIXED_CONNECTION_ACCOUNT' ? {fixedAccount:true} : {}),
      ...(role === 'assistant' && typeof runId === 'string' ? {runId} : {})};
  }
}

export function portalTurnBody(requestId: string, message: string, replayOf?: string) {
  // 普通轮次与嵌入 SDK 采用同一协议。引擎仅对已声明的可选写意图生效，重放仍受只读约束。
  return { requestId, inputs: { message }, ...(replayOf ? { readOnlyReplayOf: replayOf } : { assistantIntentMode: 'per-operation' }) };
}

export function readTranscript(snapshot: unknown): Transcript {
  const view = record(snapshot);
  const mark = view?.eventWatermark;
  if (!Number.isSafeInteger(mark) || Number(mark) < 0 || !Array.isArray(view?.messages))
    throw Error('会话快照缺少可用的事件游标或消息');
  const messages: Message[] = [];
  for (const row of view.messages) {
    const item = message(String(row.seq), row.role, row.content);
    if (item) messages.push(item);
  }
  return {cursor: String(mark), messages, failure: '', active: false, calls: new Map(), technicalNames: new Set()};
}

type SourceEvent = {seq?: string; type: string; data: unknown; occurredAt?: string};
export function applySourceEvent(state: Transcript, event: SourceEvent) {
  const data = record(event.data);
  if (event.type === "turn/start") { state.calls.clear(); state.active = true; state.failure = ""; }
  if (event.type === "turn/end") {
    state.active = false;
    state.failure = data?.status === "FAILED" || data?.reason === "error" ? "本轮未完成，请检查问题后重试。" : "";
  }
  if (event.type === "tool/call" && typeof data?.name === "string") state.technicalNames.add(data.name);
  const id = data?.callId;
  if (typeof id === "string" && event.type === "tool/call" && !state.calls.has(id)) state.calls.set(id, "业务工具 · 已请求");
  if (typeof id === "string" && event.type === "tool/result") {
    const status = toolReceiptState(data ?? {});
    const when = event.occurredAt && Date.parse(event.occurredAt);
    state.calls.set(id, "业务工具 · " + status + (when ? " · " + new Date(when).toLocaleTimeString([], {hour:"2-digit", minute:"2-digit"}) : ""));
  }
  if (event.type === "assistant/message" && (state.calls.size || typeof data?.previousQueryAt === "string")) {
    const message = state.messages.find(row => row.seq === event.seq && row.role === "assistant");
    if (message && state.calls.size) message.sources = [...state.calls.values()];
    else if (message && typeof data?.previousQueryAt === "string") message.previousQueryAt = data.previousQueryAt;
  }
}

/** 事件只在应用成功后推进水位。连接丢失只重开 GET，不重发用户轮次。 */
export async function followTranscript(state: Transcript, signal: AbortSignal, open: OpenStream,
  pause = () => new Promise<void>(resolve => setTimeout(resolve, 800))) {
  let failures = 0;
  while (!signal.aborted) {
    const start = state.cursor;
    try {
      await open(start, event => {
        if (signal.aborted || !cursor(event.seq) || !after(event.seq, state.cursor)) return;
        const data = record(event.data);
        const item = message(event.seq, event.type === 'user/message' ? 'user'
          : event.type === 'assistant/message' ? 'assistant' : undefined, data);
        if (item) state.messages.push(item);
        applySourceEvent(state, event);
        state.cursor = event.seq;
      });
    } catch (error) {
      if (signal.aborted) return;
      const status = Number(record(error)?.status);
      if (status && status < 500) throw error;
      if (failures >= 2) throw error;
    }
    if (signal.aborted) return;
    failures = start === state.cursor ? failures + 1 : 0;
    if (failures >= 3) throw Error('会话流已断开，请重新连接');
    await pause();
  }
}
