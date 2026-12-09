/**
 * U13 线 A：主题注入。init({theme}) → normalizeAssistantTheme 校验 →
 * assistantThemeCss 计算 → 注入 Shadow DOM :host（追加在 tokens 样式之后，
 * 等特异性后者生效）。缺省字段不注入对应变量=回退 tokens.css 现样式，
 * 不传 theme 时行为与历史逐像素一致（U13-01 向后兼容判据）。
 *
 * 文案字段优先级（F10 定稿，界面注明覆盖关系）：
 * theme.headerTitle/launcherLabel > AssistantExperience 描述（INT-03）> 平台默认。
 * 仅当 theme 传入时启用体验描述回退——保证不传 theme 的嵌入保持历史行为。
 * 对比度护栏：textOn 与 brandColor <4.5:1 自动切黑白回退并 console 提示。
 */
import {
  assistantThemeCss,
  normalizeAssistantTheme,
  resolveAssistantMode,
  themeHostAttributes,
  type NormalizedAssistantTheme,
} from "../../shared/assistant-theme";
import type { Widget } from "./types";

const SYSTEM_DARK_QUERY = "(prefers-color-scheme: dark)";
const STYLE_MARKER = "data-assistant-theme";

export type AssistantThemeController = {
  /** 重新应用主题（预览面板即时换肤复用同一入口）。 */
  update(theme: NormalizedAssistantTheme): void;
  /** INT-03 回退：theme 未传文案字段时采用体验描述标题。 */
  applyExperienceFallback(description: unknown): void;
  dispose(): void;
};

export function applyAssistantTheme(
  widget: Widget,
  rawTheme: unknown,
): AssistantThemeController | null {
  if (rawTheme === undefined || rawTheme === null) return null;
  const theme = normalizeAssistantTheme(rawTheme);
  const root = widget.root;
  let style = root.querySelector<HTMLStyleElement>("style[" + STYLE_MARKER + "]");
  if (!style) {
    style = document.createElement("style");
    style.setAttribute(STYLE_MARKER, "");
    root.append(style); // tokens 样式在前，主题变量在后覆盖
  }

  const media = widget.host.ownerDocument?.defaultView?.matchMedia?.(
    SYSTEM_DARK_QUERY,
  );
  let current = theme;
  let noteShown = false;

  const render = () => {
    const mode = resolveAssistantMode(current, !!media?.matches);
    const { css, contrastNote } = assistantThemeCss(current, mode);
    style!.textContent = css;
    for (const [key, value] of Object.entries(themeHostAttributes(current)))
      widget.host.setAttribute(key, value);
    for (const key of ["data-density", "data-position"])
      if (!(key in themeHostAttributes(current))) widget.host.removeAttribute(key);
    applyLabels();
    if (contrastNote && !noteShown) {
      noteShown = true; // 同一实例只提示一次，避免逐帧刷屏
      console.warn("[agent-platform-assistant] " + contrastNote);
    }
  };

  const titleElement = () =>
    widget.drawer.querySelector<HTMLElement>("header strong");
  const ballElement = () => widget.ball;

  function applyLabels() {
    // theme 优先；未传该字段时保留当前值（init 阶段=平台默认，
    // 体验描述加载后由 applyExperienceFallback 回退补齐）。
    if (current.headerTitle !== undefined) {
      const title = titleElement();
      if (title) title.textContent = current.headerTitle;
    }
    if (current.launcherLabel !== undefined) {
      const ball = ballElement();
      if (ball) {
        ball.textContent = current.launcherLabel;
        ball.setAttribute("aria-label", current.launcherLabel);
      }
    }
  }

  // mode=auto：跟随系统明暗；宿主移除后监听自清（不依赖宿主调 dispose）。
  const onSystemChange = () => {
    if (!widget.host.isConnected) {
      media?.removeEventListener?.("change", onSystemChange);
      return;
    }
    render();
  };
  if (current.mode === "auto")
    media?.addEventListener?.("change", onSystemChange);

  render();

  return {
    update(next) {
      if (current.mode === "auto" && next.mode !== "auto")
        media?.removeEventListener?.("change", onSystemChange);
      if (next.mode === "auto" && current.mode !== "auto")
        media?.addEventListener?.("change", onSystemChange);
      current = next;
      render();
    },
    applyExperienceFallback(description) {
      if (!description || typeof description !== "object") return;
      const title = (description as { title?: unknown }).title;
      if (current.headerTitle === undefined && typeof title === "string" && title.trim()) {
        const element = titleElement();
        if (element) element.textContent = title.trim().slice(0, 64);
      }
    },
    dispose() {
      media?.removeEventListener?.("change", onSystemChange);
    },
  };
}
