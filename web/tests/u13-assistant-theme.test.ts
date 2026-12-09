// U13 助手样式主题化：主题契约（线 A）校验/派色/对比度护栏 + 线 B k-means 提色
// （确定性初始化、±20° 主色相、纯白底回退）+ 向后兼容与覆盖关系的源断言。
// 纯函数直接单测；SDK 注入与界面文案按 assistant-visual 同口径源断言
// （readFileSync；css?raw 在 vitest 下返回空）。
import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  assistantThemeCss,
  buildThemedEmbedHtml,
  contrastRatio,
  guardedTextOn,
  normalizeAssistantTheme,
  relativeLuminance,
  resolveAssistantMode,
  serializeAssistantTheme,
  themeHostAttributes,
  themeVariables,
} from "../shared/assistant-theme";
import {
  extractThemeFromImageData,
  hueDistance,
  kmeans,
  pickBrandColor,
  samplePixels,
} from "../shared/assistant-theme-extract";

const read = (name: string) =>
  readFileSync(new URL("../" + name, import.meta.url), "utf8");

/** 构造 RGBA 像素：rows 为 [hex, 行数] 的分段填色（每色整段连续，聚类可分离）。 */
function pixels(width: number, height: number, bands: Array<[string, number]>): Uint8ClampedArray {
  const data = new Uint8ClampedArray(width * height * 4);
  const hexToRgb = (hex: string) => {
    const body = hex.replace("#", "");
    return [
      Number.parseInt(body.slice(0, 2), 16),
      Number.parseInt(body.slice(2, 4), 16),
      Number.parseInt(body.slice(4, 6), 16),
    ] as const;
  };
  const total = bands.reduce((sum, [, rows]) => sum + rows, 0);
  let offset = 0;
  for (const [hex, rows] of bands) {
    const [r, g, b] = hexToRgb(hex);
    const count = Math.round((rows / total) * width * height);
    for (let i = 0; i < count; i++) {
      const p = (offset + i) * 4;
      data[p] = r;
      data[p + 1] = g;
      data[p + 2] = b;
      data[p + 3] = 255;
    }
    offset += count;
  }
  return data;
}

describe("U13 主题契约：白名单+类型+枚举校验", () => {
  it("九项全量合法入参归一：hex 小写化、#rgb 展开、枚举原样保留", () => {
    const theme = normalizeAssistantTheme({
      brandColor: "#0EA5E9",
      surface: "#0f1",
      textOn: "#FFFFFF",
      radius: 16,
      density: "compact",
      position: "bl",
      launcherLabel: " 业务助手 ",
      headerTitle: "订单业务助手",
      mode: "auto",
    });
    expect(theme).toEqual({
      brandColor: "#0ea5e9",
      surface: "#00ff11",
      textOn: "#ffffff",
      radius: 16,
      density: "compact",
      position: "bl",
      launcherLabel: "业务助手",
      headerTitle: "订单业务助手",
      mode: "auto",
    });
  });

  it("白名单外字段直接拒绝；非对象拒绝；空对象=全默认（现样式）", () => {
    expect(() => normalizeAssistantTheme({ brand: "#0ea5e9" })).toThrow(/不支持字段/);
    expect(() => normalizeAssistantTheme("dark")).toThrow(/必须是对象/);
    expect(() => normalizeAssistantTheme(["#0ea5e9"])).toThrow(/必须是对象/);
    expect(normalizeAssistantTheme({})).toEqual({});
    expect(normalizeAssistantTheme(undefined)).toEqual({});
  });

  it("枚举护栏：radius 四档之外/密度/位置/明暗非法值被拒；颜色与文案类型被拒", () => {
    for (const bad of [3, 10, 20, "12", 8.5]) {
      expect(() => normalizeAssistantTheme({ radius: bad as never })).toThrow(/radius/);
    }
    expect(() => normalizeAssistantTheme({ density: "roomy" })).toThrow(/cozy\/compact/);
    expect(() => normalizeAssistantTheme({ position: "tr" })).toThrow(/br\/bl/);
    expect(() => normalizeAssistantTheme({ mode: "sepia" })).toThrow(/dark\/light\/auto/);
    expect(() => normalizeAssistantTheme({ brandColor: "skyblue" })).toThrow(/#rgb/);
    expect(() => normalizeAssistantTheme({ launcherLabel: 3 as never })).toThrow(/字符串/);
    expect(() => normalizeAssistantTheme({ headerTitle: "长".repeat(65) })).toThrow(/64/);
    expect(normalizeAssistantTheme({ launcherLabel: "　" })).toEqual({});
  });
});

describe("U13 对比度护栏（U13-04）", () => {
  it("#777 底+白字：4.48:1 <4.5 → 自动切黑白回退（取对比度更高侧）并给出 console 文案", () => {
    const guarded = guardedTextOn("#777777", "#ffffff");
    expect(guarded.requestedRatio).toBeLessThan(4.5);
    expect(guarded.requestedRatio).toBeGreaterThan(4.4); // 卡面口径 4.48:1
    expect(guarded.fallback).toBe(true);
    expect(guarded.textOn).toBe("#000000"); // 黑 4.69:1 > 白 4.48:1
    expect(guarded.note).toContain("4.48:1 低于 4.5:1");
    expect(guarded.ratio).toBeGreaterThanOrEqual(4.5);
    expect(contrastRatio(guarded.textOn, "#777777")).toBeGreaterThanOrEqual(4.5);
  });

  it("达标组合原样保留；黑/白对比度基准=21", () => {
    const ok = guardedTextOn("#0f172a", "#ffffff");
    expect(ok.fallback).toBe(false);
    expect(ok.textOn).toBe("#ffffff");
    expect(contrastRatio("#000000", "#ffffff")).toBeCloseTo(21, 1);
    expect(relativeLuminance("#000000")).toBe(0);
  });

  it("SDK 注入侧有 console 提示接线；同实例只提示一次", () => {
    const source = read("assistant.js/src/theme.ts");
    expect(source).toContain('console.warn("[agent-platform-assistant] " + contrastNote)');
    expect(source).toContain("noteShown = true");
  });
});

describe("U13 CSS 变量派生（brandColor 派生 hover/subtle/gradient 边界）", () => {
  it("主色派生四件套 + textOn 缺省按可读性派生（构造性达标）", () => {
    const vars = themeVariables(normalizeAssistantTheme({ brandColor: "#0ea5e9" }), "dark");
    expect(vars.cssText).toContain("--brand-primary:#0ea5e9;");
    expect(vars.cssText).toContain("--brand-primary-light:rgba(14,165,233,0.15);");
    expect(vars.cssText).toContain("--brand-primary-dark:");
    const hover = vars.cssText.match(/--brand-primary-hover:(#[0-9a-f]{6});/)![1];
    expect(relativeLuminance(hover)).toBeGreaterThan(relativeLuminance("#0ea5e9"));
    expect(vars.effective.textOn).toBe("#000000"); // 暗青底黑字更可读
    expect(contrastRatio(vars.effective.textOn, "#0ea5e9")).toBeGreaterThanOrEqual(4.5);
  });

  it("显式 textOn 走护栏并回写 --wa-on-brand；未传 brandColor 不注入品牌变量（=现样式）", () => {
    const guarded = themeVariables(
      normalizeAssistantTheme({ brandColor: "#777777", textOn: "#ffffff" }),
      "dark",
    );
    expect(guarded.contrastNote).toContain("已自动回退为黑色");
    expect(guarded.cssText).toContain("--wa-on-brand:#000000;");
    const plain = themeVariables(normalizeAssistantTheme({ radius: 8 }), "dark");
    expect(plain.cssText).not.toContain("--brand-primary:");
    expect(plain.cssText).not.toContain("--wa-on-brand:");
  });

  it("surface 明暗域派生：浅色表面配浅色域 ink/line/语义文字，color-scheme 跟随", () => {
    const light = themeVariables(normalizeAssistantTheme({ surface: "#f5f7fa" }), "light");
    expect(light.cssText).toContain("color-scheme:light;");
    expect(light.cssText).toContain("--ink:#101828;");
    expect(light.cssText).toContain("--st-fail-text:#dc2626;");
    const dark = themeVariables(normalizeAssistantTheme({ surface: "#0f1623" }), "dark");
    expect(dark.cssText).toContain("color-scheme:dark;");
    expect(dark.cssText).toContain("--ink:#f1f5f9;");
  });

  it("assistantThemeCss：radius 进 --wa-radius；compact 派生行距与气泡 padding 变量", () => {
    const themed = assistantThemeCss(
      normalizeAssistantTheme({ radius: 8, density: "compact" }),
      "dark",
    );
    expect(themed.css).toContain("--wa-radius:8px;");
    expect(themed.css).toContain("--wa-line-height:1.5;");
    expect(themed.css).toContain("--wa-bubble-pad:8px;");
    expect(themeHostAttributes(normalizeAssistantTheme({ position: "bl", density: "compact" })))
      .toEqual({ "data-density": "compact", "data-position": "bl" });
  });

  it("mode=auto 跟随系统解析；缺省 dark", () => {
    expect(resolveAssistantMode(normalizeAssistantTheme({ mode: "auto" }), false)).toBe("light");
    expect(resolveAssistantMode(normalizeAssistantTheme({ mode: "auto" }), true)).toBe("dark");
    expect(resolveAssistantMode(normalizeAssistantTheme({}), true)).toBe("dark");
  });
});

describe("U13 线 B：风格图提色（k-means k=6 迭代≤10，确定性）", () => {
  it("GSA 风格截图模拟：主色落品牌蓝主色相 ±20° 内；派生 textOn 达标；surface 转中性暗域", () => {
    // 类工作台截图：白底 UI + 品牌蓝按钮/头带 + 深灰文字 + 浅灰描边 + 绿色点缀
    const result = extractThemeFromImageData(
      pixels(200, 100, [
        ["#f8f9fa", 60],
        ["#1a73e8", 15],
        ["#202124", 10],
        ["#dadce0", 8],
        ["#34a853", 7],
      ]),
    );
    expect(result.fallback).toBe("none");
    expect(hueDistance(result.brand, "#1a73e8")).toBeLessThanOrEqual(20);
    const theme = result.draft;
    expect(theme.brandColor?.toLowerCase()).toBe(result.brand.toLowerCase());
    expect(theme.mode).toBe("dark");
    expect(contrastRatio(theme.textOn!, result.brand)).toBeGreaterThanOrEqual(4.5);
    expect(relativeLuminance(theme.surface!)).toBeLessThan(0.2);
    expect(theme.radius).toBeUndefined(); // 算法只产草稿：档位/文案留给人工
    expect(theme.headerTitle).toBeUndefined();
    // 提色结果确定性：同输入两次一致
    const again = extractThemeFromImageData(
      pixels(200, 100, [
        ["#f8f9fa", 60],
        ["#1a73e8", 15],
        ["#202124", 10],
        ["#dadce0", 8],
        ["#34a853", 7],
      ]),
    );
    expect(again.brand).toBe(result.brand);
  });

  it("纯白底图：触发中位明度回退，不产出黑色主色", () => {
    const white = extractThemeFromImageData(pixels(64, 64, [["#ffffff", 1]]));
    expect(white.fallback).toBe("median-lightness");
    expect(relativeLuminance(white.brand)).toBeGreaterThan(0.5); // 非黑主色
    expect(contrastRatio(white.draft.textOn!, white.brand)).toBeGreaterThanOrEqual(4.5);
    const swatched = pickBrandColor(kmeans(new Array(256).fill({ r: 255, g: 255, b: 255 })));
    expect(swatched.fallback).toBe("median-lightness");
  });

  it("纯黑底图同样触发回退（中位明度簇），textOn 派生仍可读", () => {
    const black = extractThemeFromImageData(pixels(64, 64, [["#000000", 1]]));
    expect(black.fallback).toBe("median-lightness");
    expect(contrastRatio(black.draft.textOn!, black.brand)).toBeGreaterThanOrEqual(4.5);
  });

  it("透明像素不参与聚类；k-means 迭代收敛（≤10）", () => {
    const data = pixels(16, 16, [["#16a34a", 1]]);
    for (let i = 3; i < data.length; i += 8) data[i] = 0; // 一半像素 alpha=0
    const clusters = kmeans(samplePixels(data));
    expect(clusters).toHaveLength(1);
    expect(clusters[0].hex).toBe("#16a34a");
  });
});

describe("U13 复制 init 片段与序列化（线 A 交付）", () => {
  it("独立宿主 HTML：init + theme JSON（仅显式字段）+ 出票代理占位", () => {
    const html = buildThemedEmbedHtml({
      appCode: "orders",
      theme: normalizeAssistantTheme({ brandColor: "#2563eb", radius: 8, headerTitle: "订单助手" }),
    });
    expect(html).toContain("window.AIAssistant.init(");
    expect(html).toContain('appCode: "orders"');
    expect(html).toContain('"brandColor": "#2563eb"');
    expect(html).toContain('"radius": 8');
    expect(html).toContain('"headerTitle": "订单助手"');
    expect(html).not.toContain('"density"');
    expect(html).toContain("/embed/ticket");
    expect(html).toContain("/static/assistant.js");
    expect(buildThemedEmbedHtml({ appCode: "orders", theme: {} })).toContain("theme: {}");
  });

  it("serializeAssistantTheme 只保留显式设置字段", () => {
    expect(serializeAssistantTheme(normalizeAssistantTheme({ density: "compact" }))).toEqual({
      density: "compact",
    });
  });
});

describe("U13 向后兼容与覆盖关系（源断言，U13-01/T-U13 #6）", () => {
  it("widget.css 回退链=现样式：无 theme 时变量缺省值与历史值逐像素一致", () => {
    const css = read("assistant.js/src/widget.css");
    expect(css).toContain("color:var(--wa-on-brand,var(--surface))");
    expect(css).toContain("border-radius:var(--wa-radius,6px)"); // button/.send=6
    expect(css).toContain("border-radius:var(--wa-radius,12px)"); // bubble=12
    expect(css).toContain("border-radius:var(--wa-radius,8px)"); // textarea/卡片=8
    expect(css).toContain("padding:var(--wa-bubble-pad,12px)");
    expect(css).toContain("line-height:var(--wa-line-height,1.7)");
    expect(css).toContain(':host([data-position="bl"]) .ball{right:auto;left:24px}');
    expect(css).toContain(':host([data-position="bl"]) .drawer{right:auto;left:0');
  });

  it("init：theme 先校验后挂载；未传 theme 不注入任何主题样式", () => {
    const main = read("assistant.js/src/main.ts");
    expect(main).toContain("normalizeAssistantTheme(options.theme)");
    expect(main).toContain("? applyAssistantTheme(widget, theme)");
    // 既有 init 契约保持（assistant-visual 同口径复核）
    expect(main).toContain('if (!/^https?:\\/\\//.test(options.endpoint))');
    expect(main).toContain("themeController?.dispose()");
  });

  it("types：init({theme}) 可选载荷；runtime 体验加载后按覆盖关系回退", () => {
    const types = read("assistant.js/src/types.ts");
    expect(types).toContain("theme?: AssistantTheme");
    const runtime = read("assistant.js/src/runtime.ts");
    expect(runtime).toContain("theme?.applyExperienceFallback(projection.description)");
  });

  it("SDK 注入：样式追加在 tokens 之后覆盖 :host；文案 theme 优先、未传回退体验描述", () => {
    const theme = read("assistant.js/src/theme.ts");
    expect(theme).toContain('root.append(style)'); // tokens 样式在前，主题变量在后覆盖
    expect(theme).toContain("current.headerTitle !== undefined");
    expect(theme).toContain("current.launcherLabel !== undefined");
    expect(theme).toContain('description as { title?: unknown }).title');
    expect(theme).toContain('title.trim().slice(0, 64)');
    // mode=auto：跟随系统；宿主移除后监听自清
    expect(theme).toContain('media?.addEventListener?.("change", onSystemChange)');
    expect(theme).toContain("!widget.host.isConnected");
  });

  it("管理台界面注明覆盖关系；预览用真 assistant.js 组件；面板挂第七面板", () => {
    const panel = read("admin/src/pages/integration/AssistantThemePanel.vue");
    expect(panel).toContain("headerTitle / launcherLabel 以主题参数优先");
    expect(panel).toContain("from \"../../../../assistant.js/src/widget\"");
    expect(panel).toContain("applyAssistantTheme(widget, draftToTheme())");
    expect(panel).toContain("extractThemeFromImageFile(file, previewMode)");
    expect(panel).toContain("复制即用（不落库）");
    const consolePage = read("admin/src/pages/integration/IntegrationConsolePage.vue");
    expect(consolePage).toContain('key: "theme"');
    expect(consolePage).toContain("<AssistantThemePanel v-else-if=\"active === 'theme'\"");
  });

  it("AppShell 顶栏三选弹出（浅色/深色/跟随系统）；shared/theme.ts 三态语义未动", () => {
    const shell = read("admin/src/AppShell.vue");
    expect(shell).toContain('command="light"');
    expect(shell).toContain('command="dark"');
    expect(shell).toContain('command="auto"');
    expect(shell).toContain("@command=\"setTheme\"");
    const theme = read("shared/theme.ts");
    expect(theme).toContain('export type ThemePref = "auto" | "light" | "dark";');
    expect(theme).toContain("function toggleTheme()");
  });
});
