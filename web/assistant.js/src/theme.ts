import { assistantThemeCss, normalizeAssistantTheme, resolveAssistantMode, resolveAssistantBrand, brandPalette, type NormalizedAssistantTheme, type BrandIcon } from "../../shared/assistant-theme";
import type { Widget } from "./types";
export type AssistantThemeController = {
    update(theme: NormalizedAssistantTheme): void;
    applyExperienceFallback(description: unknown, appName?: string): void;
    dispose(): void;
};
const marks: Record<BrandIcon, string> = { assistant: "M12 2l2.5 7.5L22 12l-7.5 2.5L12 22l-2.5-7.5L2 12l7.5-2.5Z", book: "M3 4h6q3 0 3 3q0-3 3-3h6v15h-6q-3 0-3 2q0-2-3-2H3z M12 7v14", search: "M20 20l-5-5 M17 10a7 7 0 1 1-14 0a7 7 0 0 1 14 0", message: "M3 4h18v13H9l-6 4z" };
function drawMark(root: ShadowRoot, icon: BrandIcon) {
    const mount = root.querySelector(".brand-mark");
    if (!mount || mount.getAttribute("data-icon") === icon)
        return;
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg"), path = document.createElementNS(svg.namespaceURI, "path");
    for (const [key, value] of Object.entries({ viewBox: "0 0 24 24", width: "20", height: "20", fill: "none", stroke: "currentColor", "stroke-width": "1.7", "stroke-linejoin": "round", "stroke-linecap": "round" }))
        svg.setAttribute(key, value);
    path.setAttribute("d", marks[icon]);
    svg.append(path);
    mount.replaceChildren(svg);
    mount.setAttribute("data-icon", icon);
}
export function applyAssistantTheme(widget: Widget, rawTheme: unknown = {}): AssistantThemeController {
    let host = normalizeAssistantTheme(rawTheme);
    let description: Record<string, any> = {}, name = "";
    const root = widget.root, style = document.createElement("style");
    style.setAttribute("data-assistant-theme", "");
    root.append(style);
    const defaultLauncher = widget.ball ? [...widget.ball.childNodes].map(n => n.cloneNode(true)) : [];
    const media = widget.host.ownerDocument.defaultView?.matchMedia?.("(prefers-color-scheme: dark)");
    const render = () => {
        // Recompute every property, including inherited labels. No value survives a revision or app change.
        const brand = description.resultPresentation?.assistantBrand;
        const resolved = resolveAssistantBrand(brand, host, name || description.appName || description.title || "");
        const mode = resolveAssistantMode(resolved.theme, !!media?.matches);
        const palette = brandPalette(resolved.theme.brandColor, mode);
        style.textContent = assistantThemeCss({ ...resolved.theme, ...palette }, mode).css;
        widget.host.setAttribute("data-assistant-mode", mode);
        const title = widget.drawer.querySelector<HTMLElement>("header strong");
        if (title) {
            title.textContent = resolved.theme.headerTitle!;
            title.title = resolved.theme.headerTitle!;
        }
        if (widget.ball) {
            if (resolved.sources.launcherLabel === "平台默认")
                widget.ball.replaceChildren(...defaultLauncher.map(n => n.cloneNode(true)));
            else
                widget.ball.textContent = resolved.theme.launcherLabel!;
            widget.ball.setAttribute("aria-label", resolved.theme.launcherLabel!);
            widget.ball.title = resolved.theme.launcherLabel!;
        }
        drawMark(root, resolved.icon);
    };
    const onSystemChange = () => { if (!widget.host.isConnected)
        media?.removeEventListener?.("change", onSystemChange);
    else
        render(); };
    media?.addEventListener?.("change", onSystemChange);
    render();
    return {
        update(next) { host = normalizeAssistantTheme(next); render(); },
        applyExperienceFallback(value, appName = "") { description = value && typeof value === "object" ? value : {}; name = appName; render(); },
        dispose() { media?.removeEventListener?.("change", onSystemChange); style.remove(); }
    };
}
