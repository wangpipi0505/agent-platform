/**
 * U13 助手样式主题化——主题契约 AssistantTheme（线 A 配置 / 线 B 风格图提色
 * 两条线共用的唯一载荷）。随 init({theme}) 传入助手 SDK；缺省字段=现样式
 * （不传 theme 时行为与历史逐像素一致，向后兼容判据 U13-01）。
 *
 * 本模块只做纯函数：校验（白名单+类型+枚举）、对比度护栏（WCAG 2.x 相对
 * 亮度）、简单混色派生（hover/subtle/gradient 边界色与中性色，不引库）、
 * :host CSS 变量文本生成。SDK 注入与管理台预览共用同一份实现。
 */

/** 九项主题契约（全部可选；未传字段回退平台默认=现样式）。 */
export type AssistantTheme = {
  /** 主色（按钮/链接/焦点/用户气泡/悬浮球），#rgb 或 #rrggbb。 */
  brandColor?: string;
  /** 面板表面色（抽屉/输入区底色），#rgb 或 #rrggbb。 */
  surface?: string;
  /** 主色上的文字色；与 brandColor 对比度 <4.5:1 自动切黑白回退。 */
  textOn?: string;
  /** 圆角档位（4/8/12/16 四档）。 */
  radius?: number;
  /** 密度：cozy=宽松（默认）/ compact=紧凑（行距与气泡 padding 收紧）。 */
  density?: "cozy" | "compact";
  /** 悬浮球位置：br=右下（默认）/ bl=左下。 */
  position?: "br" | "bl";
  /** 悬浮球文案；缺省回退 AssistantExperience（INT-03），再缺省平台默认。 */
  launcherLabel?: string;
  /** 抽屉标题；缺省回退 AssistantExperience（INT-03），再缺省平台默认。 */
  headerTitle?: string;
  /** 主题明暗：dark（默认）/ light / auto（跟随系统 prefers-color-scheme）。 */
  mode?: "dark" | "light" | "auto";
};

/** 校验归一后的主题（hex 已展开为 #rrggbb）。 */
export type NormalizedAssistantTheme = {
  brandColor?: string;
  surface?: string;
  textOn?: string;
  radius?: number;
  density?: "cozy" | "compact";
  position?: "br" | "bl";
  launcherLabel?: string;
  headerTitle?: string;
  mode?: "dark" | "light" | "auto";
};

export type ResolvedAssistantMode = "dark" | "light";

/** 白名单键集合：未知键直接拒绝（T-U13 主题契约项）。 */
export const ASSISTANT_THEME_KEYS = [
  "brandColor",
  "surface",
  "textOn",
  "radius",
  "density",
  "position",
  "launcherLabel",
  "headerTitle",
  "mode",
] as const;

export const ASSISTANT_THEME_RADII = [4, 8, 12, 16] as const;

const HEX_PATTERN = /^#([0-9a-f]{3}|[0-9a-f]{6})$/i;

const TEXT_FIELD_LIMITS: Record<string, number> = {
  launcherLabel: 16,
  headerTitle: 64,
};

/** #rgb/#rrggbb → {r,g,b}；非法返回 null（校验层负责报错）。 */
export function parseHexColor(value: string): { r: number; g: number; b: number } | null {
  const match = HEX_PATTERN.exec(value.trim());
  if (!match) return null;
  let body = match[1];
  if (body.length === 3)
    body = body
      .split("")
      .map((c) => c + c)
      .join("");
  return {
    r: Number.parseInt(body.slice(0, 2), 16),
    g: Number.parseInt(body.slice(2, 4), 16),
    b: Number.parseInt(body.slice(4, 6), 16),
  };
}

function clamp8(value: number): number {
  return Math.max(0, Math.min(255, Math.round(value)));
}

export function rgbToHex({ r, g, b }: { r: number; g: number; b: number }): string {
  const part = (v: number) => clamp8(v).toString(16).padStart(2, "0");
  return "#" + part(r) + part(g) + part(b);
}

/** 简单线性混色（不引库）：t=0 返回 a，t=1 返回 b。 */
export function mixHex(a: string, b: string, t: number): string {
  const ca = parseHexColor(a);
  const cb = parseHexColor(b);
  if (!ca || !cb) return a;
  return rgbToHex({
    r: ca.r + (cb.r - ca.r) * t,
    g: ca.g + (cb.g - ca.g) * t,
    b: ca.b + (cb.b - ca.b) * t,
  });
}

/** WCAG 2.x 相对亮度（sRGB 线性化）。 */
export function relativeLuminance(hex: string): number {
  const rgb = parseHexColor(hex);
  if (!rgb) return 0;
  const channel = (raw: number) => {
    const v = raw / 255;
    return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
  };
  return (
    0.2126 * channel(rgb.r) + 0.7152 * channel(rgb.g) + 0.0722 * channel(rgb.b)
  );
}

/** WCAG 对比度（≥1，≤21）。 */
export function contrastRatio(a: string, b: string): number {
  const la = relativeLuminance(a);
  const lb = relativeLuminance(b);
  const [hi, lo] = la >= lb ? [la, lb] : [lb, la];
  return (hi + 0.05) / (lo + 0.05);
}

export const CONTRAST_THRESHOLD = 4.5;

/**
 * 对比度护栏：requested 与 brand 对比度 <4.5:1 时自动切黑白回退（取对比度
 * 更高的一侧）并返回提示文案；达标则原样返回。U13-04 用例：#777 底+白字。
 * ratio=回退后实际对比度；requestedRatio=原请求组合的对比度（提示文案口径）。
 */
export function guardedTextOn(
  brand: string,
  requested: string,
): {
  textOn: string;
  ratio: number;
  requestedRatio: number;
  fallback: boolean;
  note?: string;
} {
  const brandRgb = parseHexColor(brand);
  const requestedRgb = requested && parseHexColor(requested);
  // 主色非法或请求色非法时不猜（校验层已拦截；防御式回退黑白）。
  if (!brandRgb || (requested && !requestedRgb)) {
    return {
      textOn: "#000000",
      ratio: 0,
      requestedRatio: 0,
      fallback: true,
      note: "颜色格式不合法，已回退黑白",
    };
  }
  const requestedRatio = contrastRatio(requested, brand);
  if (requestedRatio >= CONTRAST_THRESHOLD)
    return { textOn: requested, ratio: requestedRatio, requestedRatio, fallback: false };
  const black = contrastRatio("#000000", brand);
  const white = contrastRatio("#ffffff", brand);
  const textOn = black >= white ? "#000000" : "#ffffff";
  return {
    textOn,
    ratio: Math.max(black, white),
    requestedRatio,
    fallback: true,
    note:
      "助手主题：textOn 与 brandColor 对比度 " +
      requestedRatio.toFixed(2) +
      ":1 低于 4.5:1，已自动回退为" +
      (textOn === "#000000" ? "黑色" : "白色") +
      "文字以保证可读。",
  };
}

/** 主色上可读性最优的黑白（用于缺省 textOn 派生；构造性达标 ≥4.5）。 */
export function bestReadableTextOn(brand: string): string {
  return contrastRatio("#000000", brand) >= contrastRatio("#ffffff", brand)
    ? "#000000"
    : "#ffffff";
}

/**
 * init({theme}) 入参校验：白名单+类型+枚举；非法抛错（与 endpoint/ticket
 * 校验同口径）。未传/空对象返回空归一（=现样式）。
 */
export function normalizeAssistantTheme(input: unknown): NormalizedAssistantTheme {
  if (input === undefined || input === null) return {};
  if (typeof input !== "object" || Array.isArray(input))
    throw Error("theme 必须是对象");
  const raw = input as Record<string, unknown>;
  for (const key of Object.keys(raw))
    if (!ASSISTANT_THEME_KEYS.includes(key as (typeof ASSISTANT_THEME_KEYS)[number]))
      throw Error("theme 不支持字段：" + key);
  const out: NormalizedAssistantTheme = {};
  const color = (key: string) => {
    const value = raw[key];
    if (value === undefined) return;
    if (typeof value !== "string" || !HEX_PATTERN.test(value.trim()))
      throw Error("theme." + key + " 必须是 #rgb 或 #rrggbb 颜色");
    const rgb = parseHexColor(value);
    if (!rgb) throw Error("theme." + key + " 必须是 #rgb 或 #rrggbb 颜色");
    out[key as "brandColor"] = rgbToHex(rgb); // 小写 #rrggbb（#rgb 展开）
  };
  color("brandColor");
  color("surface");
  color("textOn");
  if (raw.radius !== undefined) {
    if (typeof raw.radius !== "number" || !Number.isInteger(raw.radius))
      throw Error("theme.radius 必须是数字");
    if (!ASSISTANT_THEME_RADII.includes(raw.radius as (typeof ASSISTANT_THEME_RADII)[number]))
      throw Error("theme.radius 只允许 " + ASSISTANT_THEME_RADII.join("/") + " 四档");
    out.radius = raw.radius;
  }
  if (raw.density !== undefined) {
    if (raw.density !== "cozy" && raw.density !== "compact")
      throw Error("theme.density 只允许 cozy/compact");
    out.density = raw.density;
  }
  if (raw.position !== undefined) {
    if (raw.position !== "br" && raw.position !== "bl")
      throw Error("theme.position 只允许 br/bl");
    out.position = raw.position;
  }
  for (const key of ["launcherLabel", "headerTitle"] as const) {
    const value = raw[key];
    if (value === undefined) continue;
    if (typeof value !== "string") throw Error("theme." + key + " 必须是字符串");
    const trimmed = value.trim();
    if (!trimmed) continue;
    if (trimmed.length > TEXT_FIELD_LIMITS[key])
      throw Error("theme." + key + " 长度不能超过 " + TEXT_FIELD_LIMITS[key] + " 字符");
    out[key] = trimmed;
  }
  if (raw.mode !== undefined) {
    if (raw.mode !== "dark" && raw.mode !== "light" && raw.mode !== "auto")
      throw Error("theme.mode 只允许 dark/light/auto");
    out.mode = raw.mode;
  }
  return out;
}

/** mode 解析：auto 跟随系统；缺省 dark（平台默认暗色）。 */
export function resolveAssistantMode(
  theme: NormalizedAssistantTheme,
  systemPrefersDark: boolean,
): ResolvedAssistantMode {
  const mode = theme.mode ?? "dark";
  if (mode === "auto") return systemPrefersDark ? "dark" : "light";
  return mode;
}

// 平台默认色板（= tokens.css 现样式暗色段；light 段为 html.light 映射值）。
const DARK_DEFAULTS = {
  surface: "#0f1623",
  bg: "#121b2c",
  ink: "#f1f5f9",
  muted: "#94a3b8",
  line: "#24354f",
  failText: "#fca5a5",
  suspendText: "#fcd34d",
};
const LIGHT_DEFAULTS = {
  surface: "#ffffff",
  bg: "#f5f7fa",
  ink: "#101828",
  muted: "#475467",
  line: "#dfe3ea",
  failText: "#dc2626",
  suspendText: "#b45309",
};

export type ThemeVariableSet = {
  /** 直接写入 :host{} 的 CSS 变量文本（含尾分号的声明列表）。 */
  cssText: string;
  /** 护栏提示（textOn 被回退时非空，注入方负责 console 提示）。 */
  contrastNote?: string;
  /** 派生后实际生效的主色/文字色（预览面板展示用）。 */
  effective: { brandColor: string; textOn: string; surface: string };
};

/**
 * CSS 变量计算：brandColor 派生 hover/subtle/gradient 边界色（简单混色）；
 * surface 按明暗派生 ink/line/muted/bg。未传字段不注入对应变量=回退
 * tokens.css 现样式（向后兼容）。radius/density/position 不走色板变量，
 * 由 wa-* 变量与 host 数据属性承载（见 assistant.js/src/theme.ts）。
 */
export function themeVariables(
  theme: NormalizedAssistantTheme,
  mode: ResolvedAssistantMode,
): ThemeVariableSet {
  const neutral = mode === "light" ? LIGHT_DEFAULTS : DARK_DEFAULTS;
  const lines: string[] = [];
  lines.push("color-scheme:" + mode + ";");
  const surface = theme.surface ?? neutral.surface;
  const surfaceIsLight = relativeLuminance(surface) >= 0.25;
  lines.push("--surface:" + surface + ";");
  // 派生中性四件套（ink/line/muted/bg）：与 surface 同域（同明暗）派生。
  const ink = surfaceIsLight ? LIGHT_DEFAULTS.ink : DARK_DEFAULTS.ink;
  lines.push("--ink:" + ink + ";");
  lines.push("--line:" + mixHex(surface, ink, 0.18) + ";");
  lines.push("--surface-2:" + (surfaceIsLight ? "#f4f6f9" : "#1c2633") + ";");
  lines.push("--surface-3:" + (surfaceIsLight ? "#eef1f6" : "#263343") + ";");
  lines.push("--muted:" + (surfaceIsLight ? "#49586c" : "#b4c0d0") + ";");
  lines.push("--bg:" + mixHex(surface, ink, 0.06) + ";");
  // 语义文字色跟随明暗域（浅色表面配亮色域语义文字，避免暗值不可读）。
  const semantic = surfaceIsLight
    ? {ok:"#086a49",fail:"#b22536",suspend:"#795000",run:"#2459a8",wait:"#49586c"}
    : {ok:"#74d6ad",fail:"#ff9da6",suspend:"#f5cb75",run:"#89baff",wait:"#b4c0d0"};
  for (const [state,color] of Object.entries(semantic)) {
    lines.push("--st-"+state+":"+color+";","--st-"+state+"-text:"+color+";");
  }

  let brandColor = "";
  let textOn = "";
  let contrastNote: string | undefined;
  if (theme.brandColor) {
    brandColor = theme.brandColor;
    const hoverTarget = mode === "light" || surfaceIsLight ? "#000000" : "#ffffff";
    const hoverMix = mode === "light" || surfaceIsLight ? 0.14 : 0.2;
    lines.push("--brand-primary:" + brandColor + ";");
    lines.push("--brand-primary-hover:" + mixHex(brandColor, hoverTarget, hoverMix) + ";");
    lines.push("--brand-primary-dark:" + mixHex(brandColor, "#ffffff", 0.35) + ";");
    lines.push(
      "--brand-primary-light:rgba(" +
        hexToRgbTriple(brandColor) +
        ",0.15);",
    );
    // textOn：显式传入走护栏；缺省按可读性派生黑白（构造性达标）。
    const guarded =
      theme.textOn !== undefined
        ? guardedTextOn(brandColor, theme.textOn)
        : {
            textOn: bestReadableTextOn(brandColor),
            ratio: contrastRatio(bestReadableTextOn(brandColor), brandColor),
            fallback: false,
            note: undefined,
          };
    textOn = guarded.textOn;
    contrastNote = guarded.note;
    lines.push("--wa-on-brand:" + textOn + ";");
  }
  return {
    cssText: lines.join(""),
    contrastNote,
    effective: {
      brandColor: brandColor || (mode === "light" ? "#0284c7" : "#0ea5e9"),
      textOn: textOn || neutral.surface,
      surface,
    },
  };
}

function hexToRgbTriple(hex: string): string {
  const rgb = parseHexColor(hex)!;
  return rgb.r + "," + rgb.g + "," + rgb.b;
}

/** host 数据属性（密度/位置）；SDK 设置在 <agent-platform-assistant> 上。 */
export function themeHostAttributes(
  theme: NormalizedAssistantTheme,
): Record<string, string> {
  const attrs: Record<string, string> = {};
  if (theme.density === "compact") attrs["data-density"] = "compact";
  if (theme.position === "bl") attrs["data-position"] = "bl";
  return attrs;
}

/** 完整 :host 主题样式文本（SDK 与预览面板共用；追加在 tokens 样式之后）。 */
export function assistantThemeCss(
  theme: NormalizedAssistantTheme,
  mode: ResolvedAssistantMode,
): { css: string; contrastNote?: string } {
  const vars = themeVariables(theme, mode);
  const wa: string[] = [];
  if (theme.radius !== undefined) wa.push("--wa-radius:" + theme.radius + "px;");
  if (theme.density === "compact") {
    wa.push("--wa-line-height:1.5;");
    wa.push("--wa-bubble-pad:8px;");
  }
  const css = ":host{" + vars.cssText + wa.join("") + "}";
  return { css, contrastNote: vars.contrastNote };
}

/** 仅序列化显式设置的字段（复制 init 片段/落库草稿用）。 */
export function serializeAssistantTheme(
  theme: NormalizedAssistantTheme,
): AssistantTheme {
  const out: AssistantTheme = {};
  for (const key of ASSISTANT_THEME_KEYS) {
    const value = theme[key];
    if (value !== undefined) out[key] = value as never;
  }
  return out;
}

export const BRAND_ICONS = ["assistant", "book", "search", "message"] as const;
export type BrandIcon = typeof BRAND_ICONS[number];
type BrandFields = Pick<AssistantTheme, "brandColor" | "mode" | "launcherLabel" | "headerTitle">;
export type AssistantBrand = BrandFields & {
  schemaVersion: 1; style: "default" | "custom"; icon?: BrandIcon; allowHostOverrides?: boolean;
};
const BRAND_FIELDS = ["brandColor", "mode", "headerTitle", "launcherLabel"] as const;

/** Old nine-field snippets remain parseable. Only the versioned brand contract controls a standard panel. */
export function normalizeAssistantBrand(raw: unknown): AssistantBrand {
  if (raw === undefined) return {schemaVersion:1, style:"default"};
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) throw Error("品牌设置必须是对象");
  const data=raw as Record<string,unknown>;
  if (data.schemaVersion!==1 || (data.style!=="default" && data.style!=="custom")) throw Error("不支持此品牌版本或样式");
  const allowed = data.style==="custom" ? ["schemaVersion","style","icon","allowHostOverrides",...BRAND_FIELDS] : ["schemaVersion","style"];
  for(const key of Object.keys(data)) if(!allowed.includes(key)) throw Error("该样式不支持字段 "+key);
  const theme=normalizeAssistantTheme(Object.fromEntries(BRAND_FIELDS.filter(k=>data[k]!==undefined).map(k=>[k,data[k]])));
  const out:AssistantBrand={schemaVersion:1,style:data.style,...theme};
  if (data.icon!==undefined) {
    if(!BRAND_ICONS.includes(data.icon as BrandIcon)) throw Error("请选择平台提供的图标");
    out.icon=data.icon as BrandIcon;
  }
  if (data.allowHostOverrides!==undefined) {
    if(typeof data.allowHostOverrides!=="boolean") throw Error("宿主覆盖开关必须是布尔值");
    out.allowHostOverrides=data.allowHostOverrides;
  }
  return out;
}

export function resolveAssistantBrand(raw:unknown, host:AssistantTheme={}, appName="") {
  const ref=normalizeAssistantBrand(raw);
  const theme:BrandFields={headerTitle:appName.trim().slice(0,64)||"智能助手", launcherLabel:"打开智能助手",mode:"auto"};
  const sources={headerTitle:appName.trim()?"应用名称":"平台默认",launcherLabel:"平台默认",brandColor:"平台默认",mode:"系统",icon:"平台默认"};
  if(ref.style==="custom") {
    const approvedHost = ref.allowHostOverrides ? normalizeAssistantTheme(host) : {};
    for(const key of BRAND_FIELDS) {
      if(ref[key]!==undefined) { (theme as Record<string,unknown>)[key]=ref[key]; sources[key]="体验修订"; }
      if(approvedHost[key]!==undefined) { (theme as Record<string,unknown>)[key]=approvedHost[key]; sources[key]="宿主"; }
    }
    if(ref.icon) sources.icon="体验修订";
  }
  return {theme, sources, icon:ref.icon ?? "assistant"};
}

/** Maintain contrast against the panel as well as the primary button's label. */
export function brandPalette(raw:string|undefined, mode:ResolvedAssistantMode) {
  const surface=mode==="dark"?"#121923":"#ffffff";
  const chosen=raw ?? (mode==="dark"?"#89baff":"#2459c4");
  let brandColor=chosen;
  const backgrounds=[surface,mode==="dark"?"#263343":"#eef1f6"];
  for(let i=1;i<=20 && backgrounds.some(bg=>contrastRatio(brandColor,bg)<4.5);i++) brandColor=mixHex(chosen,mode==="dark"?"#ffffff":"#000000",i/20);
  const textOn=bestReadableTextOn(brandColor);
  return {surface,brandColor,textOn, adjusted:brandColor!==chosen,ratio:contrastRatio(brandColor,textOn)};
}

export type ThemedEmbedContext = {
  appCode: string;
  platformBase?: string;
  hostBackendBase?: string;
  integrationId?: string;
  theme: NormalizedAssistantTheme;
};

/**
 * U13「复制 init 片段」：独立宿主 HTML（复制即用，U13-02 判据），在 U04
 * 第⑧步嵌入模板的 init 参数中填入 theme JSON（仅显式设置的字段）。
 * 与向导模板同构：endpoint/出票代理为占位符，凭据不出浏览器。
 */
export function buildThemedEmbedHtml(ctx: ThemedEmbedContext): string {
  const base = ctx.platformBase || "https://<平台网关地址>";
  const backend = ctx.hostBackendBase || "https://<宿主后端地址>";
  const themeJson = JSON.stringify(serializeAssistantTheme(ctx.theme), null, 2).replaceAll("<", "\\u003c").replace(
    /\n/g,
    "\n    ",
  );
  return `<!doctype html>
<html lang="zh-CN">
<head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>助手嵌入预览（应用 ${ctx.appCode}）</title></head>
<body style="font-family:system-ui;margin:0;min-height:100vh">
<!-- U13 助手主题嵌入片段（应用 ${ctx.appCode}）：复制即用；theme 未传字段=平台默认，文案字段未传回退应用体验描述（INT-03）。 -->
<div id="agent-platform-assistant"></div>
<script src="${base}/static/assistant.js"><\/script>
<script>
  window.AIAssistant.init({
    endpoint: "${base}",
    appCode: "${ctx.appCode}",${ctx.integrationId ? `\n    integrationId: "${ctx.integrationId}",` : ""}
    // U13 助手主题参数（与集成控制台预览一致；未设置的字段保持平台默认）：
    theme: ${themeJson},
    // 从宿主后端换取 300 秒出票短票（凭据不出浏览器）：
    ticket: function () {
      return fetch("${backend}/embed/ticket", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        credentials: "include",
      }).then(function (r) { return r.json(); }).then(function (b) { return b.ticket; });
    },
  });
<\/script>
</body>
</html>`;
}
