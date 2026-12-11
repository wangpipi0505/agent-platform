import type { HostEventEnvelope } from "../../shared/assistant-host-events";
import type { AssistantTheme } from "../../shared/assistant-theme";

export type { AssistantThemeController } from "./theme";

/** Scalar values allowed in the host page context (contract §5.1). */
export type PageContextValue = string | number | boolean;

/** Page context supplied by the host for one open/update call. */
export type PageContext = Record<string, PageContextValue>;

/** Host-supplied embed options. The ticket callback stays on the host backend. */
export type AssistantOptions = {
  endpoint: string;
  appCode: string;
  /** Ask the host backend for a fresh ticket. It validates the selector against its credential. */
  ticket: (selector?: { environment: string }) => Promise<string>;
  context?: PageContext;
  /** Optional environment selector; the verified ticket remains its authorization ceiling. */
  environment?: string;
  /** Manual mode keeps external business references entirely host-supplied. */
  businessIntentMode?: "automatic" | "manual";
  /** Proposed immutable configuration; the server verifies the effective version. */
  configReleaseId?: string;
  /** Defaults to true: the SDK renders its own floating launcher. */
  autoLauncher?: boolean;
  /** Explicit host element that owns the assistant. Re-init replaces its instance. */
  mount?: HTMLElement;
  /** Integration profile id used only to correlate result events. */
  integrationId?: string;
  /** Same-page callback for the seven standard result events (contract §4). */
  onHostEvent?: (event: HostEventEnvelope) => void;
  /**
   * 可选宿主品牌覆盖。缺省采用已发布体验或平台默认。旧版布局字段仍可传入，
   * 统一桌面布局由 SDK 控制。
   */
  theme?: AssistantTheme;
};

/** Data-only lifecycle events; the event bridge stays an additive step 2 surface. */
export type AssistantEvent = "open" | "close" | "session" | "destroy";

export type AssistantEventPayload = {
  open: { pageContext: PageContext; appCode: string };
  close: { appCode: string };
  session: { sessionId: string; appCode: string };
  destroy: { appCode: string };
};

export type AssistantOpenOptions = {
  pageContext?: PageContext;
};

/** Host lifecycle surface. All methods are additive over the original destroy. */
export type AssistantHandle = {
  open(options?: AssistantOpenOptions): void;
  close(): void;
  updateContext(pageContext: PageContext): void;
  on<E extends AssistantEvent>(
    event: E,
    listener: (payload: AssistantEventPayload[E]) => void,
  ): () => void;
  off<E extends AssistantEvent>(
    event: E,
    listener: (payload: AssistantEventPayload[E]) => void,
  ): void;
  /** Data-only standard result events; no functions or DOM handles. */
  onHostEvent(listener: (event: HostEventEnvelope) => void): () => void;
  destroy(): void;
};

/** Shadow-DOM handles owned by the widget layer. */
export type Widget = {
  host: HTMLElement;
  root: ShadowRoot;
  drawer: HTMLElement;
  log: HTMLElement;
  error: HTMLElement;
  connection: HTMLElement;
  send: HTMLButtonElement;
  close: HTMLButtonElement;
  input: HTMLTextAreaElement;
  experience: HTMLElement;
  welcome: HTMLElement;
  capabilities: HTMLElement;
  prompts: HTMLElement;
  experienceNote: HTMLElement;
  ball?: HTMLElement;
};

/** A declared input control rendered next to the message box. */
export type ExtraInput = {
  field: any;
  control: HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement;
};
