/**
 * U15（审计页规范化）：结构化查询与 CSV 导出的纯函数层。
 *
 * 数据源是既有 /admin/audit 投影（engine 权威审计：run_event ∪ 集成任务控制审计，
 * 单次 ≤500 行）——本模块只做显示层过滤与导出，不发明新数据。
 * 时间口径：后端返回 UTC ISO 串；时间范围（1h/24h/7d）以"当前时间-范围"比较
 * createdAt，与运行中心统计窗口同口径。
 */

export interface AuditRow {
  runId?: string | null;
  principalId?: string | null;
  seq?: number | null;
  type?: string | null;
  /** payload 为后端 TraceStore.json 序列化的 JSON 字符串（也可能缺失） */
  payload?: unknown;
  createdAt?: string | null;
  /** 后端投影行允许附加字段（useLocalSort 需要 string 索引签名） */
  [key: string]: unknown;
}

/** 快捷时间范围：空串=不限（默认全量）。 */
export type AuditTimeRange = "" | "1h" | "24h" | "7d";

export const AUDIT_TIME_RANGES: Array<{ value: AuditTimeRange; label: string }> = [
  { value: "", label: "全部时间" },
  { value: "1h", label: "最近 1 小时" },
  { value: "24h", label: "最近 24 小时" },
  { value: "7d", label: "最近 7 天" },
];

const RANGE_MS: Record<Exclude<AuditTimeRange, "">, number> = {
  "1h": 3_600_000,
  "24h": 24 * 3_600_000,
  "7d": 7 * 24 * 3_600_000,
};

/** createdAt 解析失败=不在此范围（不猜时间）；range 为空恒真。 */
export function withinTimeRange(
  createdAt: string | null | undefined,
  range: AuditTimeRange,
  now: number = Date.now(),
): boolean {
  if (!range) return true;
  const bound = RANGE_MS[range];
  if (!bound) return true;
  if (typeof createdAt !== "string" || !createdAt) return false;
  const time = Date.parse(createdAt.replace(/(\.\d{3})\d+/, "$1"));
  if (!Number.isFinite(time)) return false;
  return now - time <= bound;
}

export interface AuditFilter {
  range: AuditTimeRange;
  /** 操作者精确筛选（下拉选项=结果集内既有主体）；空=不限 */
  principal: string;
  /** 审计事件类型（audit.type 字典域原值）；空=不限 */
  type: string;
  /** 关键词：命中运行编码或上下文 JSON 文本 */
  keyword: string;
}

export const EMPTY_AUDIT_FILTER: AuditFilter = { range: "", principal: "", type: "", keyword: "" };

export function hasAuditFilter(filter: AuditFilter): boolean {
  return Boolean(filter.range || filter.principal || filter.type || filter.keyword.trim());
}

/** U15-02 三条件组合查询：时间范围+主体+动作类型（关键词可选叠加）。 */
export function filterAuditRows(rows: AuditRow[], filter: AuditFilter, now: number = Date.now()): AuditRow[] {
  const keyword = filter.keyword.trim().toLowerCase();
  return rows.filter((row) => {
    if (!withinTimeRange(row.createdAt, filter.range, now)) return false;
    if (filter.principal && String(row.principalId ?? "") !== filter.principal) return false;
    if (filter.type && String(row.type ?? "") !== filter.type) return false;
    if (keyword) {
      const runId = String(row.runId ?? "").toLowerCase();
      const payload = typeof row.payload === "string" ? row.payload.toLowerCase() : "";
      if (!runId.includes(keyword) && !payload.includes(keyword)) return false;
    }
    return true;
  });
}

/** 主体下拉选项：结果集内去重排序（不引入额外接口）。 */
export function auditPrincipals(rows: AuditRow[]): string[] {
  const values = new Set<string>();
  for (const row of rows) {
    const principal = String(row.principalId ?? "").trim();
    if (principal) values.add(principal);
  }
  return [...values].sort((a, b) => a.localeCompare(b));
}

/** 卡面口径：导出=当前筛选结果，前端生成；>5000 行提示分批（当前接口上限 500 行，防御性保留）。 */
export const AUDIT_EXPORT_LIMIT = 5000;

function csvCell(value: unknown): string {
  const text = value === null || value === undefined ? "" : String(value);
  return /[",\r\n]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
}

/**
 * CSV 文本（含 \uFEFF BOM，Excel 中文兼容）。列=运行编码/事件/操作者/序号/发生时间/上下文。
 * 事件列给 audit.type 字典中文（漏配兜底原值），原码另起一列保留追溯。
 */
export function buildAuditCsv(
  rows: AuditRow[],
  labelOf: (value: string | null | undefined) => string,
): string {
  const header = ["运行编码", "事件", "事件原码", "操作者", "序号", "发生时间", "上下文JSON"];
  const lines = [header.map(csvCell).join(",")];
  for (const row of rows) {
    lines.push(
      [
        row.runId ?? "",
        labelOf(row.type),
        row.type ?? "",
        row.principalId ?? "",
        row.seq ?? "",
        row.createdAt ?? "",
        typeof row.payload === "string" ? row.payload : row.payload == null ? "" : JSON.stringify(row.payload),
      ]
        .map(csvCell)
        .join(","),
    );
  }
  return "\uFEFF" + lines.join("\r\n");
}
