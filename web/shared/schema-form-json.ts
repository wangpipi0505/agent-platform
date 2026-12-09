/**
 * SchemaForm 的纯函数层（无 Vue、无 IO）：
 *
 * 1. 方言归一——平台方言里 `type: ["string","null"]` 与 `nullable: true` 是同一件事的两种
 *    写法（与 shared/schema-dialect.ts 的识别口径一致），表单生成前先归一成单一具体类型
 *    + nullable 标记；未声明 type 时按形状推断（有 properties=object、有 items=array、
 *    有 enum=枚举）。
 * 2. 值脚手架——按 schema 的 default 或类型生成初始值（避免让构建人员从纯 JSON 起步）。
 * 3. 源码模式错误行定位——JSON.parse 的报文位置与 ajv 的 JSON Pointer 都映射回
 *    格式化源文本的行号，供编辑器选中定位。
 *
 * 测试在 tests/schema-form.test.ts。
 */

export type ConcreteType = "object" | "array" | "string" | "number" | "integer" | "boolean" | "null";

export interface NormalizedType {
  /** 归一后的单一具体类型；完全无法判断时回退 "string"。 */
  type: ConcreteType;
  /** 原始写法中是否声明了可空（type 数组含 "null" 或 nullable: true）。 */
  nullable: boolean;
  /** type 关键字是否缺失（按形状推断得出）。 */
  inferred: boolean;
}

export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** 平台方言归一：type 数组/nullable 关键字/形状推断，三种来源收敛为单一类型。 */
export function normalizeType(schema: unknown): NormalizedType {
  if (!isRecord(schema)) return { type: "string", nullable: false, inferred: true };
  const raw = schema.type;
  const names: string[] = [];
  let declared = false;
  if (typeof raw === "string") {
    names.push(raw);
    declared = true;
  } else if (Array.isArray(raw)) {
    declared = raw.length > 0;
    for (const member of raw) if (typeof member === "string" && !names.includes(member)) names.push(member);
  }
  let nullable = names.includes("null");
  if (schema.nullable === true) nullable = true;
  const concrete = names.filter((name) => name !== "null");
  let type = concrete[0] as ConcreteType | undefined;
  let inferred = !declared || concrete.length === 0;
  if (inferred) {
    if (schema.properties !== undefined || schema.additionalProperties !== undefined) type = "object";
    else if (schema.items !== undefined) type = "array";
    else if (schema.enum !== undefined) type = typeof (schema.enum as unknown[])?.[0] as ConcreteType;
    else if (schema.format === "binary") type = "string";
    else type = "string";
  }
  if (!VALID_TYPES.includes(type as ConcreteType)) type = "string";
  return { type: type as ConcreteType, nullable, inferred };
}

const VALID_TYPES: string[] = ["object", "array", "string", "number", "integer", "boolean", "null"];

/** enum 走 select；其余类型按声明返回。 */
export function enumValues(schema: unknown): unknown[] | undefined {
  if (isRecord(schema) && Array.isArray(schema.enum) && schema.enum.length > 0) return schema.enum as unknown[];
  return undefined;
}

/** string 的 maxLength（或"长文"提示阈值判断用）：缺失返回 undefined。 */
export function maxLengthOf(schema: unknown): number | undefined {
  if (isRecord(schema) && typeof schema.maxLength === "number") return schema.maxLength;
  return undefined;
}

/** string 长文阈值：声明 ≥80 或当前内容 ≥80 字时自动 textarea（卡面 §2）。 */
export const LONG_TEXT_THRESHOLD = 80;
export function isLongText(schema: unknown, value: unknown): boolean {
  const max = maxLengthOf(schema);
  if (max !== undefined && max >= LONG_TEXT_THRESHOLD) return true;
  return typeof value === "string" && value.length >= LONG_TEXT_THRESHOLD;
}

/**
 * 按 schema 生成初始值：default 优先（浅拷贝对象/数组防止跨实例污染）；
 * 无 default 时按类型脚手架（不产出 "" / 0 这类假数据，留空=提交时省略该字段）。
 */
export function emptyValueFor(schema: unknown): unknown {
  if (isRecord(schema) && schema.default !== undefined) {
    const fallback = schema.default;
    return typeof fallback === "object" && fallback !== null ? clone(fallback) : fallback;
  }
  const { type } = normalizeType(schema);
  if (type === "object") return {};
  if (type === "array") return [];
  return undefined;
}

export function clone<T>(value: T): T {
  if (value === undefined) return value;
  return JSON.parse(JSON.stringify(value)) as T;
}

export interface SourcePosition {
  line: number;
  column: number;
}

/** 1 起始的行号；越界时夹取到末行。 */
function positionOfOffset(text: string, offset: number): SourcePosition {
  const safe = Math.max(0, Math.min(offset, text.length));
  let line = 1;
  let column = 1;
  for (let i = 0; i < safe; i++) {
    if (text.charCodeAt(i) === 10) {
      line++;
      column = 1;
    } else column++;
  }
  return { line, column };
}

/** 从 JSON.parse 的报文里取行号（V8：position N 或 line L column C 两种格式）。 */
export function locateParseError(text: string, message: string): SourcePosition | undefined {
  const lineColumn = /line (\d+) column (\d+)/.exec(message);
  if (lineColumn) return { line: Number(lineColumn[1]), column: Number(lineColumn[2]) };
  const at = /position (\d+)/.exec(message);
  if (at) return positionOfOffset(text, Number(at[1]));
  return undefined;
}

/**
 * 把 ajv 的 JSON Pointer（如 /modelBinding/modelEntryId 或 /skillRefs/0/code）映射回
 * 格式化 JSON 源文本的行号：逐层扫描键名/数组下标的引号字面量，取最后一个匹配层。
 * 找不到时返回 undefined（调用方退化为不定位，只展示错误文案）。
 */
export function locatePointer(text: string, pointer: string): SourcePosition | undefined {
  if (!pointer || pointer === "/") return { line: 1, column: 1 };
  const tokens = pointer.split("/").slice(1).map((t) => t.replace(/~1/g, "/").replace(/~0/g, "~"));
  let offset = 0;
  for (const token of tokens) {
    const found = findToken(text, offset, token);
    if (found < 0) return undefined;
    offset = found + 1;
  }
  return positionOfOffset(text, offset);
}

/** 在 [from, end) 里找 `"token"`（键或字符串值）或数组下标 token 的下一个出现位置。 */
function findToken(text: string, from: number, token: string): number {
  const quoted = `"${escapeJson(token)}"`;
  const index = text.indexOf(quoted, from);
  if (index >= 0) return index;
  // 数字下标可能不带引号（数组）。
  const bare = text.indexOf(token, from);
  return bare;
}

function escapeJson(token: string): string {
  return token.replace(/\\/g, "\\\\").replace(/"/g, '\\"');
}

/** 数值输入的 range 校验文案（字段级 rule 复用）。 */
export function describeRange(schema: unknown): string | undefined {
  if (!isRecord(schema)) return undefined;
  const min = typeof schema.minimum === "number" ? schema.minimum : undefined;
  const max = typeof schema.maximum === "number" ? schema.maximum : undefined;
  if (min === undefined && max === undefined) return undefined;
  if (min !== undefined && max !== undefined) return `${min}–${max}`;
  if (min !== undefined) return `≥${min}`;
  return `≤${max}`;
}

/**
 * ajv（2020-12）编译前的可空归一：`nullable: true` 不是 2020-12 关键字（OpenAPI 方言），
 * 编译成 type 数组补 "null"；`type: ["T","null"]` 原生支持、保持不变。深拷贝返回，不改入参。
 */
export function normalizeNullableForAjv(schema: unknown): unknown {
  const walk = (node: unknown): unknown => {
    if (Array.isArray(node)) return node.map(walk);
    if (!isRecord(node)) return node;
    const out: Record<string, unknown> = { ...node };
    if (out.nullable === true) {
      const type = out.type;
      if (typeof type === "string") out.type = [type, "null"];
      else if (Array.isArray(type) && !type.includes("null")) out.type = [...type, "null"];
      else if (type === undefined) out.type = ["null"];
      delete out.nullable;
    }
    for (const [key, value] of Object.entries(out)) out[key] = walk(value);
    return out;
  };
  return walk(schema);
}

/** ajv 单条错误的中文呈现 + 表单路径（点号路径，供字段就地显示）。 */
export function formatAjvError(error: {
  instancePath?: string;
  message?: string;
  params?: Record<string, unknown>;
}): { path: string; text: string } {
  const instancePath = error.instancePath || "";
  const params = error.params || {};
  const keywordText = ajvMessageText(error.message || "", params);
  // 必填缺失错误的 instancePath 指向父对象，就地显示应落在缺失字段上。
  const missing = params.missingProperty;
  const path = [instancePath, typeof missing === "string" ? missing : ""]
    .filter((part) => Boolean(part))
    .join("/")
    .split("/")
    .filter(Boolean)
    .map((token) => token.replace(/~1/g, "/").replace(/~0/g, "~"))
    .join(".");
  return { path, text: keywordText };
}

/** 常用 ajv 报文 → 中文；未覆盖的给"路径 + 原文"兜底（不虚构语义）。 */
function ajvMessageText(message: string, params: Record<string, unknown>): string {
  const missing = params.missingProperty;
  if (message.startsWith("must have required property")) return `缺少必填字段 ${String(missing)}`;
  if (message.startsWith("must be equal to one of the allowed values"))
    return `取值必须是允许的枚举之一${Array.isArray(params.allowedValues) ? `：${(params.allowedValues as unknown[]).map(String).join("、")}` : ""}`;
  const typeMap: Record<string, string> = {
    string: "字符串",
    number: "数值",
    integer: "整数",
    boolean: "布尔值",
    object: "对象",
    array: "数组",
    null: "null",
  };
  const typeMatch = /must be (string|number|integer|boolean|object|array|null)/.exec(message);
  if (typeMatch) return `类型必须是${typeMap[typeMatch[1]]}${params.type ? `（当前为 ${String(params.type)}）` : ""}`;
  if (/must be <= \d+/.test(message)) return `超出上限 ${String(params.limit)}`;
  if (/must be >= \d+/.test(message)) return `低于下限 ${String(params.limit)}`;
  if (message.startsWith("must NOT be longer than")) return `长度超过上限 ${String(params.limit)}`;
  if (message.startsWith("must NOT be shorter than")) return `长度低于下限 ${String(params.limit)}`;
  if (message.startsWith("must NOT have fewer than")) return `至少 ${String(params.limit)} 项`;
  if (message.startsWith("must NOT have more than")) {
    if (String(message).includes("characters")) return `长度超过上限 ${String(params.limit)}`;
    if (String(message).includes("properties")) return `属性数量超出上限`;
    return `至多 ${String(params.limit)} 项`;
  }
  return message;
}
