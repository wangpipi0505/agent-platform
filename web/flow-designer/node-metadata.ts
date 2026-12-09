import schema from "../../contracts/graph-definition.schema.json";
import { definitionIssues } from "./validation";
export type MappingRow = {
  key: string;
  source: "literal" | "variable";
  type: string;
  value: string;
};
const names: Record<string, string> = {
  START: "开始",
  END: "结束",
  LLM: "模型推理",
  SKILL: "技能调用",
  CONDITION: "条件分支",
  CODE: "表达式转换",
  RETRIEVE: "检索技能",
  CONFIRM: "人工确认",
  AGENT: "智能体循环",
  ONTOLOGY: "本体调用（待配置）",
};
export const nodeTypes = schema.properties.nodes.items.properties.type.enum.map(
  (type) => ({ type, label: names[type] || type }),
);
export function rowsFromMap(value: Record<string, any> = {}): MappingRow[] {
  return Object.entries(value || {}).map(([key, v]) => ({
    key,
    source:
      typeof v === "string" && /^\$\{.*\}$/.test(v) ? "variable" : "literal",
    type:
      v === null
        ? "NULL"
        : Array.isArray(v)
          ? "ARRAY"
          : typeof v === "object"
            ? "OBJECT"
            : typeof v === "number"
              ? "NUMBER"
              : typeof v === "boolean"
                ? "BOOLEAN"
                : "STRING",
    value: typeof v === "string" ? v : JSON.stringify(v),
  }));
}
export function mapFromRows(rows: MappingRow[]) {
  const value: Record<string, any> = {};
  for (const row of rows) {
    if (!row.key.trim()) throw new Error("请填写参数名称");
    if (Object.hasOwn(value, row.key))
      throw new Error("参数名称重复：" + row.key);
    if (["__proto__", "prototype", "constructor"].includes(row.key))
      throw new Error("不允许此参数名称");
    let v: any = row.value;
    if (row.source === "variable") {
      if (!/^\$\{.+\}$/.test(v))
        throw new Error(row.key + " 请选择完整变量引用");
    } else if (row.type === "NUMBER") {
      if (!String(v).trim() || !Number.isFinite(Number(v)))
        throw new Error(row.key + " 必须是有效数字");
      v = Number(v);
    } else if (row.type === "BOOLEAN") {
      if (!["true", "false"].includes(v))
        throw new Error(row.key + " 必须为true或false");
      v = v === "true";
    } else if (row.type === "NULL") v = null;
    else if (["OBJECT", "ARRAY"].includes(row.type)) {
      v = JSON.parse(v);
      if (
        row.type === "ARRAY"
          ? !Array.isArray(v)
          : v === null || typeof v !== "object" || Array.isArray(v)
      )
        throw new Error(row.key + " 类型不匹配");
    }
    value[row.key] = v;
  }
  return value;
}
export function nodeIssues(definition: any) {
  const issues = definitionIssues(definition);
  const ids = new Set((definition.nodes || []).map((n: any) => n.id));
  for (const n of definition.nodes || []) {
    const add = (message: string) =>
      issues.push({ nodeId: n.id, message, path: "" });
    if (
      ["SKILL", "RETRIEVE"].includes(n.type) &&
      (!n.skillRef?.code || !n.skillRef?.version)
    )
      add("请选择技能并填写发布版本");
    if (n.type === "CODE" && !n.expression?.trim()) add("请填写转换表达式");
    if (n.type === "CONFIRM" && !n.confirmRoles?.length)
      add("请指定至少一个确认角色");
    if (n.type === "CONDITION") {
      if (!n.branches?.length) add("请添加条件分支");
      for (const b of n.branches || [])
        if (!ids.has(b.to || b.else)) add("分支目标节点不存在");
    }
  }
  return issues;
}

/** U06（台账 v1.195 列表治理批次外·画布增强）：节点类型可视化——调色板图标字形与节点描边色。
 *  颜色为低饱和区分色（与语义状态色无关，仅标识类型）；glyph 为面板/节点标签前缀字形。 */
export const TYPE_COLORS: Record<string, string> = {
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
export const TYPE_GLYPHS: Record<string, string> = {
  START: "▶",
  END: "■",
  LLM: "✦",
  SKILL: "⚙",
  CONDITION: "◆",
  CODE: "{ }",
  RETRIEVE: "⌕",
  CONFIRM: "✋",
  AGENT: "⟳",
  ONTOLOGY: "◇",
};
export function typeVisual(type: string) {
  return { color: TYPE_COLORS[type] || "#64748b", glyph: TYPE_GLYPHS[type] || "□" };
}

/** U06：节点占位几何——节点盒约 180×48，间距 40px；下拉全局扫描步进 220×120。 */
export const NODE_BOX = { w: 180, h: 48, gap: 40, stepX: 220, stepY: 120 };
export type PlacementBox = { x: number; y: number; x2: number; y2: number };

/** 画布节点 BBox → 外扩间距后的占位盒（纯函数；测试锚 tests/u06-placement.test.ts）。 */
export function padBoxes(
  boxes: { x: number; y: number; width: number; height: number }[],
): PlacementBox[] {
  const g = NODE_BOX.gap;
  return boxes.map((b) => ({
    x: b.x - g,
    y: b.y - g,
    x2: b.x + b.width + g,
    y2: b.y + b.height + g,
  }));
}

/** 点位（新节点左上角）是否与任一占位盒重叠。 */
export function hitsAny(boxes: PlacementBox[], x: number, y: number): boolean {
  return boxes.some((b) => x < b.x2 && x + NODE_BOX.w > b.x && y < b.y2 && y + NODE_BOX.h > b.y);
}

/** 全局首个不重叠网格位（下拉添加无坐标时的兜底扫描）。 */
export function nextFreePosition(boxes: PlacementBox[]): { x: number; y: number } {
  for (let y = 100; y < 2000; y += NODE_BOX.stepY)
    for (let x = 80; x < 1600; x += NODE_BOX.stepX) if (!hitsAny(boxes, x, y)) return { x, y };
  return { x: 80, y: 100 };
}

/** 就近避让：落点空闲则原样返回；被占时自落点按 40px 环扫（≤800px）找最近空闲网格位，兜底回全局扫描。 */
export function freePositionNear(
  boxes: PlacementBox[],
  p: { x: number; y: number },
): { x: number; y: number } {
  if (!hitsAny(boxes, p.x, p.y)) return p;
  for (let r = NODE_BOX.gap; r <= 800; r += NODE_BOX.gap) {
    for (let d = -r; d <= r; d += NODE_BOX.gap) {
      for (const q of [
        { x: p.x + d, y: p.y - r },
        { x: p.x + d, y: p.y + r },
        { x: p.x - r, y: p.y + d },
        { x: p.x + r, y: p.y + d },
      ]) {
        if (!hitsAny(boxes, q.x, q.y)) return q;
      }
    }
  }
  return nextFreePosition(boxes);
}
