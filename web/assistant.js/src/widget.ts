import tokenCss from "../../shared/tokens.css?raw";
import answerStyles from "../../shared/assistant-answer.css?inline";
import meterStyles from "../../shared/session-token-meter.css?inline";
import widgetCss from "./widget.css?raw";
import type { Widget } from "./types";
import { containAssistantTab } from "../../shared/assistant-desktop";

// Presentation is isolated in a shadow root; authorization remains enforced by the gateway.
// Server-provided experience text is rendered through textContent only, never as markup.
import { assistantIconPaths as paths } from '../../shared/assistant-icons';
const icon=(name:keyof typeof paths)=>`<svg width="18" height="18" viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path d="${paths[name]}"/></svg>`;
const action=(kind:keyof typeof paths,label:string,cls=String(kind))=>`<button type="button" class="${cls}" title="${label}" aria-label="${label}">${icon(kind)}</button>`;
const DRAWER = `<section class="drawer" aria-label="助手对话" role="region" style="display:none">
<header><span class="brand-mark" aria-hidden="true">${icon('mark')}</span><strong>智能助手</strong><nav aria-label="对话操作">${action('add','新建对话','new-chat')}${action('history','历史对话')}${action('expand','展开阅读')}${action('close','关闭')}</nav></header>
<div class="desktop-body"><aside id="history-pane" class="history-pane" aria-label="我的历史对话" hidden><div class="history-top"><h2>历史对话</h2><button type="button" class="history-back">返回对话</button></div><input class="history-search" type="search" placeholder="搜索已加载的对话" aria-label="搜索历史对话"><div class="history-list"></div><button class="history-more" hidden>加载更多</button></aside>
<div class="conversation">
<div class="log" tabindex="0" role="region" aria-label="对话记录"><section class="experience"><span class="intro-mark" aria-hidden="true">${icon('mark')}</span><h2>有什么可以帮你？</h2><p class="welcome"></p><div class="prompts"></div><div class="capabilities"></div><p class="experience-note"></p></section></div>
<button class="latest" hidden>回到最新消息 ↓</button>
<footer><p class="connection" role="status" aria-live="polite"></p><p class="error" role="alert"></p><details class="fields" hidden><summary>附加信息</summary><div></div></details>
<div class="composer"><textarea rows="1" aria-label="输入问题" placeholder="输入问题，或继续追问…"></textarea><div class="compose-actions"><span>Shift + Enter 换行</span><button class="send" type="button" aria-label="发送" title="发送">${icon('send')}</button></div></div><div class="token-meter-host"></div></footer></div></div></section>`;
const BALL = `<button class="ball" aria-label="打开智能助手">${icon('mark')}</button>`;

const WARNING_CSS =
  " .output-warning{color:var(--st-suspend-text);background:color-mix(in srgb, var(--st-suspend) 12%, transparent);border-left:3px solid var(--st-suspend);border-radius:6px;padding:10px 12px;white-space:normal;overflow-wrap:anywhere}";

export type MountOptions = {
  autoLauncher?: boolean;
  mount?: HTMLElement;
};

export function mountWidget(options: MountOptions = {}): Widget {
  if (!customElements.get("agent-platform-assistant"))
    customElements.define(
      "agent-platform-assistant",
      class extends HTMLElement {},
    );
  const autoLauncher = options.autoLauncher !== false;
  const host = document.createElement("agent-platform-assistant");
  const root = host.attachShadow({ mode: "open" });
  root.innerHTML = `<style>${widgetCss}\n${answerStyles}\n${meterStyles}</style>${autoLauncher ? BALL : ""}${DRAWER}`;
  const tokens = document.createElement("style");
  tokens.textContent = tokenCss
    .slice(0, tokenCss.indexOf("}") + 1)
    .replace(":root", ":host");
  tokens.textContent += WARNING_CSS;
  root.prepend(tokens);
  (options.mount ?? document.body).append(host);
  const connection = root.querySelector<HTMLElement>(".connection")!;
  return {
    host,
    root,
    drawer: root.querySelector<HTMLElement>(".drawer")!,
    log: root.querySelector<HTMLElement>(".log")!,
    error: root.querySelector<HTMLElement>(".error")!,
    connection,
    send: root.querySelector<HTMLButtonElement>(".send")!,
    close: root.querySelector<HTMLButtonElement>(".close")!,
    input: root.querySelector<HTMLTextAreaElement>("textarea")!,
    experience: root.querySelector<HTMLElement>(".experience")!,
    welcome: root.querySelector<HTMLElement>(".welcome")!,
    capabilities: root.querySelector<HTMLElement>(".capabilities")!,
    prompts: root.querySelector<HTMLElement>(".prompts")!,
    experienceNote: root.querySelector<HTMLElement>(".experience-note")!,
    ball: root.querySelector<HTMLElement>(".ball") ?? undefined,
  };
}

export function bubble(widget: Widget, text: string, role: "assistant" | "user" = "assistant"): HTMLDivElement {
  const element = document.createElement("div");
  element.className = "bubble " + role;
  element.setAttribute("aria-label", role === "user" ? "你" : "助手");
  element.textContent = text;
  widget.log.append(element);
  return element;
}

/** Validation metadata stays visually separate from business content. */
export function prependWarning(element: HTMLElement, warning: string) {
  const note = document.createElement("p");
  note.setAttribute("role", "status");
  note.className = "output-warning";
  note.textContent = warning;
  element.prepend(note);
}

/**
 * U11（卡面 §2.4 / 方案 §4 confirm 清零行）：Shadow DOM 内轻量确认条——替代原生
 * window.confirm（嵌入式场景体验割裂且样式不受控）。本确认条
 * 语义对齐 DangerConfirm（后果说明 + 确认/取消两钮，确认钮危险红底），样式走 widget
 * 同源 tokens（:host 注入的首块令牌）。同一容器重复唤起时，旧确认条按"取消"结算
 * （Promise 不悬挂）。返回 Promise<boolean>：确认=true，取消=false。
 */
const PENDING_CONFIRMS = new WeakMap<HTMLElement, (ok: boolean) => void>();

export function confirmBar(
  container: HTMLElement,
  options: {
    title: string;
    message: string;
    confirmText?: string;
    cancelText?: string;
  },
): Promise<boolean> {
  PENDING_CONFIRMS.get(container)?.(false); // 旧确认条按取消结算，避免悬挂
  return new Promise((resolve) => {
    const previous = (container.getRootNode() as Document | ShadowRoot).activeElement;
    const bar = document.createElement("dialog");
    bar.className = "confirm-bar";
    bar.setAttribute("role", "alertdialog");
    bar.setAttribute("aria-modal", "true");
    bar.setAttribute("aria-label", options.title);
    const title = document.createElement("strong");
    title.textContent = options.title;
    const message = document.createElement("p");
    message.className = "confirm-bar-message";
    message.textContent = options.message;
    const actions = document.createElement("div");
    actions.className = "confirm-bar-actions";
    const cancel = document.createElement("button");
    cancel.type = "button";
    cancel.textContent = options.cancelText ?? "取消";
    const settle = (ok: boolean) => {
      if (PENDING_CONFIRMS.get(container) !== settle) return;
      PENDING_CONFIRMS.delete(container);
      if (bar.open) bar.close();
      bar.remove();
      if (previous instanceof HTMLElement && previous.isConnected) previous.focus({preventScroll:true});
      resolve(ok);
    };
    cancel.onclick = () => settle(false);
    const confirm = document.createElement("button");
    confirm.type = "button";
    confirm.className = "confirm-bar-confirm";
    confirm.textContent = options.confirmText ?? "确认";
    confirm.onclick = () => settle(true);
    PENDING_CONFIRMS.set(container, settle);
    actions.append(cancel, confirm);
    bar.append(title, message, actions);
    container.append(bar);
    bar.addEventListener("keydown", event => containAssistantTab(event, bar));
    bar.addEventListener("cancel", event => { event.preventDefault(); settle(false); });
    bar.addEventListener("close", () => settle(false), {once:true});
    bar.showModal();
    cancel.focus();
  });
}
