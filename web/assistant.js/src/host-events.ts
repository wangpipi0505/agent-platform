
import {
  createHostEventBridge,
  type HostEventBridge,
  type HostEventEnvelope,
} from "../../shared/assistant-host-events";
import type { AssistantEvent, AssistantEventPayload } from "./types";

/**
 * Host-page coupling owned by the SDK: session handoff through the page URL,
 * the legacy lifecycle bus, and the standard result-event bridge (§4).
 * Event payloads are plain data only; functions, DOM nodes and window handles
 * never cross this boundary.
 */
const EVENTS = new Set<AssistantEvent>(["open", "close", "session", "destroy"]);

export function readSessionId(search: string, app?:string, integration="") {
  const p=new URLSearchParams(search);
  if(!app) return p.get("sessionId")||"";
  const scope=JSON.stringify([app,integration]);
  return p.get("assistantSession."+scope) ?? (!p.has("assistantScope") || p.get("assistantScope")===scope ? p.get("sessionId")||"" : "");
}

export function publishSession(id: string, app:string, integration="") {
  const url=new URL(location.href), scope=JSON.stringify([app,integration]);
  const key="assistantSession."+scope;
  if(id){url.searchParams.set(key,id);url.searchParams.set("sessionId",id);url.searchParams.set("assistantScope",scope);}
  else{url.searchParams.delete(key);if(!url.searchParams.has("assistantScope") || url.searchParams.get("assistantScope")===scope){url.searchParams.delete("sessionId");url.searchParams.delete("assistantScope");}}
  history.replaceState(history.state,"",url);
}

export type EventBus = {
  on<E extends AssistantEvent>(
    event: E,
    listener: (payload: AssistantEventPayload[E]) => void,
  ): () => void;
  off<E extends AssistantEvent>(
    event: E,
    listener: (payload: AssistantEventPayload[E]) => void,
  ): void;
  emit<E extends AssistantEvent>(
    event: E,
    payload: AssistantEventPayload[E],
  ): void;
  clear(): void;
};

export function createEventBus(): EventBus {
  const listeners = new Map<AssistantEvent, Set<(payload: any) => void>>();
  const requireEvent = (event: string) => {
    if (!EVENTS.has(event as AssistantEvent))
      throw Error("不支持的事件类型：" + event);
  };
  return {
    on(event, listener) {
      requireEvent(event);
      if (typeof listener !== "function")
        throw Error("事件监听器必须是函数");
      let set = listeners.get(event);
      if (!set) listeners.set(event, (set = new Set()));
      set.add(listener);
      return () => set.delete(listener);
    },
    off(event, listener) {
      requireEvent(event);
      listeners.get(event)?.delete(listener);
    },
    emit(event, payload) {
      if (!EVENTS.has(event)) return;
      for (const listener of [...(listeners.get(event) ?? [])]) {
        try {
          listener(payload);
        } catch {
          // A host listener must not break the assistant.
        }
      }
    },
    clear() {
      listeners.clear();
    },
  };
}

export type SdkHostEventsOptions = {
  appCode: string;
  integrationId?: string;
  /** Same-page explicit callback registered by the host at init time. */
  onEvent?: (event: HostEventEnvelope) => void;
  /** Optional iframe sender injected by the host/webapp channel. */
  transport?: (event: HostEventEnvelope) => void;
  traceId?: string;
  now?: () => Date;
};

/**
 * Standard result-event bridge. Unknown fields/versions are rejected by the
 * shared validator before delivery; only the seven declared events pass.
 */
export function createSdkHostEvents(
  options: SdkHostEventsOptions,
): HostEventBridge {
  return createHostEventBridge({
    appCode: options.appCode,
    integrationId: options.integrationId,
    onEvent: options.onEvent,
    transport: options.transport,
    traceId: options.traceId,
    now: options.now,
  });
}

export type { HostEventBridge, HostEventEnvelope };
