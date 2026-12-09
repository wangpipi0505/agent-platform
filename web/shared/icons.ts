// U11（卡面 §2.5 / 方案 §4 图标行）：全站内联 SVG 图标注册表——唯一登记点。
// 延续既有做法：不引第三方图标库，24×24 网格、stroke=currentColor、fill=none，
// 使用方以 <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" v-html="icon(name)">
// 渲染（AppShell 分组图标同款）。图标按用途分组：侧栏分组/菜单缺口、节点十类型
// （与 U06 flow-designer/node-metadata TYPE_COLORS 视觉一致：同名色值，glyph 语义对应）、
// 工具栏（刷新/列配置/导出）、消息卡（工具/计划/任务）、主题三态（浅/深/跟随系统）。
// 未知名称兜底返回空串（调用方不渲染，不抛错）。

export type IconName = string;

/** 分组/菜单图标（AppShell 五分组既有字形收编 + 常用页面缺口补齐）。 */
const ICONS: Record<IconName, string> = {
  // —— AppShell 五分组（原 groupIcons 单点收编） ——
  "group-agents":
    '<rect x="5" y="5" width="14" height="14" rx="2"/><rect x="9.5" y="9.5" width="5" height="5" rx="1"/><path d="M9 2v3M15 2v3M9 19v3M15 19v3M2 9h3M2 15h3M19 9h3M19 15h3"/>',
  "group-runs": '<path d="M3 12h4l3-7 4 14 3-7h4"/>',
  "group-assets":
    '<path d="M12 3l9 5-9 5-9-5 9-5z"/><path d="M21 13.5l-9 5-9-5"/>',
  "group-governance":
    '<path d="M12 3l7 3v5c0 4.4-2.9 7.7-7 9-4.1-1.3-7-4.6-7-9V6l7-3z"/>',
  "group-platform":
    '<path d="M4 7h16M4 12h16M4 17h16"/><circle cx="9" cy="7" r="2"/><circle cx="15" cy="12" r="2"/><circle cx="7" cy="17" r="2"/>',
  // —— 工具栏（列表页/表格工具条） ——
  refresh:
    '<path d="M20 11a8 8 0 1 0-2.3 6.3"/><path d="M20 5v6h-6"/>',
  columns:
    '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M9.5 4v16M15.5 4v16"/>',
  export:
    '<path d="M12 3v12"/><path d="M7.5 7.5 12 3l4.5 4.5"/><path d="M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4"/>',
  download:
    '<path d="M12 3v12"/><path d="M7.5 10.5 12 15l4.5-4.5"/><path d="M4 17v2a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-2"/>',
  search:
    '<circle cx="11" cy="11" r="7"/><path d="M20 20l-3.8-3.8"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  // —— 消息卡（工具/计划/任务；webapp cards 与 debug-panel ToolCallCard 行共用） ——
  "card-tool":
    '<path d="M14.7 6.3a4 4 0 0 0-5.4 5.4L4 17v3h3l5.3-5.3a4 4 0 0 0 5.4-5.4L15 12l-3-3 2.7-2.7z"/>',
  "card-plan":
    '<rect x="4" y="4" width="16" height="16" rx="2"/><path d="M8 9h8M8 13h8M8 17h5"/>',
  "card-task":
    '<rect x="4" y="4" width="16" height="16" rx="2"/><path d="M8.5 12.5l2.5 2.5 4.5-5"/>',
  // —— 主题三态（顶栏三选弹出，theme.ts auto/light/dark 同名） ——
  "theme-light":
    '<circle cx="12" cy="12" r="4"/><path d="M12 2.5v2.5M12 19v2.5M2.5 12H5M19 12h2.5M5.3 5.3l1.8 1.8M16.9 16.9l1.8 1.8M18.7 5.3l-1.8 1.8M7.1 16.9l-1.8 1.8"/>',
  "theme-dark":
    '<path d="M20 14.5A8.5 8.5 0 0 1 9.5 4a8.5 8.5 0 1 0 10.5 10.5z"/>',
  "theme-auto":
    '<rect x="3.5" y="5" width="17" height="12" rx="2"/><path d="M8.5 20.5h7M12 17v3.5"/><path d="M12 8.5a3.5 3.5 0 0 1 0 7z"/><path d="M12 8.5v7"/>',
};

/**
 * 节点十类型图标（与 U06 flow-designer/node-metadata.ts 同一组类型键；视觉语义
 * 与 TYPE_GLYPHS 一一对应：开始=播放、结束=停止、模型=星芒、技能=齿轮、条件=菱形、
 * 代码=花括号、检索=放大镜、确认=手势、代理=循环、本体=层叠。颜色复用 U06
 * TYPE_COLORS（低饱和区分色），经 nodeTypeColor(type) 取得。
 */
const NODE_ICONS: Record<string, string> = {
  START: '<circle cx="12" cy="12" r="9"/><path d="M10 8.5l6 3.5-6 3.5v-7z"/>',
  END: '<circle cx="12" cy="12" r="9"/><rect x="8.5" y="8.5" width="7" height="7" rx="1"/>',
  LLM: '<path d="M12 3l1.8 5.2L19 10l-5.2 1.8L12 17l-1.8-5.2L5 10l5.2-1.8L12 3z"/><path d="M18.5 15.5l.9 2.6 2.6.9-2.6.9-.9 2.6-.9-2.6-2.6-.9 2.6-.9.9-2.6z"/>',
  SKILL:
    '<circle cx="12" cy="12" r="3.2"/><path d="M12 4.5v2.2M12 17.3v2.2M19.5 12h-2.2M6.7 12H4.5M17.5 6.5l-1.6 1.6M8.1 15.9l-1.6 1.6M17.5 17.5l-1.6-1.6M8.1 8.1 6.5 6.5"/>',
  CONDITION: '<path d="M12 3l9 9-9 9-9-9 9-9z"/>',
  CODE: '<path d="M8.5 6 4 12l4.5 6"/><path d="M15.5 6 20 12l-4.5 6"/>',
  RETRIEVE:
    '<circle cx="11" cy="11" r="6.5"/><path d="M20 20l-4.3-4.3"/><path d="M8.5 11h5M11 8.5v5"/>',
  CONFIRM:
    '<path d="M7 11V6.5a1.5 1.5 0 0 1 3 0V11"/><path d="M10 11V5a1.5 1.5 0 0 1 3 0v6"/><path d="M13 11.5V6a1.5 1.5 0 0 1 3 0v6.5"/><path d="M16 12.5c1.5-1.5 3.5-.5 3 1.5-.7 2.8-2 5.5-4 7h-4c-1.5-1-3-3-3.5-5L6 13a1.5 1.5 0 0 1 2.5-1.5"/>',
  AGENT:
    '<path d="M4.5 12a7.5 7.5 0 0 1 13-5.2"/><path d="M17.5 3v4h-4"/><path d="M19.5 12a7.5 7.5 0 0 1-13 5.2"/><path d="M6.5 21v-4h4"/>',
  ONTOLOGY:
    '<path d="M12 3l8 4.5-8 4.5-8-4.5L12 3z"/><path d="M4 12l8 4.5 8-4.5"/><path d="M4 16.5 12 21l8-4.5"/>',
};

/** 节点类型低饱和区分色（与 U06 flow-designer/node-metadata TYPE_COLORS 同源同值）。 */
const NODE_COLORS: Record<string, string> = {
  START: "#94a3b8",
  END: "#94a3b8",
  LLM: "#8b5cf6",
  SKILL: "#0ea5e9",
  CONDITION: "#f59e0b",
  CODE: "#14b8a6",
  RETRIEVE: "#06b6d4",
  CONFIRM: "#f97316",
  AGENT: "#22c55e",
  ONTOLOGY: "#64748b",
};

/** 取图标 path 内容（24×24 网格；未知名称返回空串，调用方不渲染）。 */
export function icon(name: IconName): string {
  return ICONS[name] ?? "";
}

/** 取节点十类型图标内容；未知类型回退中性方块。 */
export function nodeTypeIcon(type: string): string {
  return (
    NODE_ICONS[type] ??
    '<circle cx="12" cy="12" r="8.5"/><path d="M8.5 12h7"/>'
  );
}

/** 节点类型区分色（U06 TYPE_COLORS 同源；未知类型中性灰）。 */
export function nodeTypeColor(type: string): string {
  return NODE_COLORS[type] ?? "#64748b";
}

/** 常用图标组合渲染属性：调用方 <svg v-bind="iconAttrs(name)"> 也可自行铺模板。 */
export function iconAttrs(name: IconName): Record<string, string | number> {
  return {
    viewBox: "0 0 24 24",
    fill: "none",
    stroke: "currentColor",
    "stroke-width": 1.7,
    "stroke-linecap": "round",
    "stroke-linejoin": "round",
    "aria-hidden": "true",
    innerHTML: icon(name),
  };
}
