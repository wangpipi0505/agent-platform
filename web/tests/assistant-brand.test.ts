import { describe, it, expect } from "vitest";
import * as contract from "../shared/assistant-theme";
describe("助手品牌与修订", () => {
    it("浅色和深色表头、工具栏及状态配色均由本次模式显式设置", () => {
        for (const mode of ["light", "dark"] as const) {
            const palette = contract.brandPalette("#aaa", mode);
            const css = contract.assistantThemeCss({ ...palette, mode }, mode).css;
            const get = (key: string) => new RegExp(key + ":(#[0-9a-f]{6});", "i").exec(css)?.[1] || "";
            for (const bg of ["--surface", "--surface-2", "--surface-3"])
                for (const color of ["--ink", "--muted", "--st-fail-text", "--st-ok-text", "--st-suspend-text"]) {
                    expect(get(bg), bg).toMatch(/^#/);
                    expect(get(color), color).toMatch(/^#/);
                    expect(contract.contrastRatio(get(bg), get(color)), mode + " " + bg + " " + color).toBeGreaterThanOrEqual(4.5);
                }
        }
    });
    it("默认和显式清除忽略宿主旧覆盖，名称和明暗继承", () => {
        expect(contract.resolveAssistantBrand(undefined, { headerTitle: "旧标题", position: "bl" }, "资料库").theme)
            .toMatchObject({ headerTitle: "资料库", launcherLabel: "打开智能助手", mode: "auto" });
        expect(contract.resolveAssistantBrand({ schemaVersion: 1, style: "default" }, { brandColor: "#fff" }, "资料库").theme.brandColor).toBeUndefined();
    });
    it("定制时逐字段覆盖，统一底色、文字色、圆角、密度和位置", () => {
        const ref = { schemaVersion: 1, style: "custom", allowHostOverrides: true, headerTitle: "修订标题", brandColor: "#abc", icon: "book" };
        expect(contract.resolveAssistantBrand({ ...ref, allowHostOverrides: false }, { headerTitle: "旧宿主" }, "资料库").theme.headerTitle).toBe("修订标题");
        const { theme, sources, icon } = contract.resolveAssistantBrand(ref, { headerTitle: "宿主标题", radius: 16, position: "bl", density: "compact", surface: "#000", textOn: "#999" }, "资料库");
        expect(theme).toEqual({ headerTitle: "宿主标题", brandColor: "#aabbcc", launcherLabel: "打开智能助手", mode: "auto" });
        expect(icon).toBe("book");
        expect(sources.headerTitle).toBe("宿主");
        expect(sources.brandColor).toBe("体验修订");
    });
    it("空白继承，受控图标与版本严格校验，默认对象不得夹带覆盖", () => {
        expect(contract.normalizeAssistantBrand({ schemaVersion: 1, style: "custom", headerTitle: "   ", mode: "auto" })).toEqual({ schemaVersion: 1, style: "custom", mode: "auto" });
        for (const ref of [{ schemaVersion: 2, style: "custom" }, { schemaVersion: 1, style: "custom", radius: 16 }, { schemaVersion: 1, style: "custom", icon: "arbitrary" }, { schemaVersion: 1, style: "default", headerTitle: "旧标题" }])
            expect(() => contract.normalizeAssistantBrand(ref)).toThrow();
    });
});
