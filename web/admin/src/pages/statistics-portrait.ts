/**
 * U15（统计页五组卡）：画像数据到视图模型的纯函数层。
 *
 * 数据源（全部既有，零新表）：
 *  ①运行量与成功率趋势 = GET /admin/operations/trend（engine 权威聚合，运行中心复用同一端点）；
 *  ②模型用量按条目 = /admin/statistics/portrait.models（model-gateway 计量台账聚合）；
 *  ③技能调用 TopN   = /admin/statistics/portrait.skills（skill-registry execution_fact，
 *                      与技能统计页同源，保证 Top1 可对账）；
 *  ④评测通过率趋势  = /admin/statistics/portrait.evaluations（monitor 报告表日序列）；
 *  ⑤确认处理时效    = 确认中心 counts + 审计行配对推导（APPROVAL_RECORDED→APPROVAL_DONE）。
 */

export interface TrendPoint {
  bucket: string;
  total: number;
  succeeded: number;
  failed: number;
  cancelled?: number;
  successRate: number | null;
}

export interface FilledTrend {
  /** 展示标签（小时桶 "MM-DD HH:00"、天桶 "MM-DD"，UTC） */
  labels: string[];
  volumes: number[];
  rates: Array<number | null>;
  /** 空桶补零后的累计运行量（校验用：Σvolumes=Σsource.total） */
  totalRuns: number;
}

function pad(value: number): string {
  return String(value).padStart(2, "0");
}

function parseUtc(text: string): Date | null {
  if (typeof text !== "string" || !text) return null;
  const normalized = text.replace(/(\.\d{3})\d+/, "$1");
  const date = new Date(normalized);
  return Number.isNaN(date.getTime()) ? null : date;
}

/**
 * 把稀疏桶补成连续序列（缺桶计 0 运行、成功率 null——不伪造成功率）。
 * step="hour" 按 bucket 整小时推进；step="day" 按自然日推进。
 */
export function fillTrendBuckets(
  points: TrendPoint[] | undefined | null,
  step: "hour" | "day",
): FilledTrend {
  const source = Array.isArray(points) ? points : [];
  const byKey = new Map<string, TrendPoint>();
  for (const point of source) {
    const date = parseUtc(point?.bucket);
    if (!date) continue;
    const key =
      step === "hour"
        ? `${date.getUTCFullYear()}-${date.getUTCMonth()}-${date.getUTCDate()}-${date.getUTCHours()}`
        : `${date.getUTCFullYear()}-${date.getUTCMonth()}-${date.getUTCDate()}`;
    byKey.set(key, point);
  }
  const labels: string[] = [];
  const volumes: number[] = [];
  const rates: Array<number | null> = [];
  let totalRuns = 0;
  if (byKey.size > 0) {
    const times = source
      .map((point) => parseUtc(point?.bucket)?.getTime())
      .filter((time): time is number => typeof time === "number");
    const cursor = new Date(Math.min(...times));
    const last = new Date(Math.max(...times));
    while (cursor <= last) {
      const key =
        step === "hour"
          ? `${cursor.getUTCFullYear()}-${cursor.getUTCMonth()}-${cursor.getUTCDate()}-${cursor.getUTCHours()}`
          : `${cursor.getUTCFullYear()}-${cursor.getUTCMonth()}-${cursor.getUTCDate()}`;
      const hit = byKey.get(key);
      labels.push(
        step === "hour"
          ? `${pad(cursor.getUTCMonth() + 1)}-${pad(cursor.getUTCDate())} ${pad(cursor.getUTCHours())}:00`
          : `${pad(cursor.getUTCMonth() + 1)}-${pad(cursor.getUTCDate())}`,
      );
      volumes.push(hit ? Number(hit.total) || 0 : 0);
      rates.push(hit && hit.successRate != null ? hit.successRate : null);
      totalRuns += hit ? Number(hit.total) || 0 : 0;
      step === "hour"
        ? cursor.setUTCHours(cursor.getUTCHours() + 1)
        : cursor.setUTCDate(cursor.getUTCDate() + 1);
    }
  }
  return { labels, volumes, rates, totalRuns };
}

export interface SkillTopRow {
  skillCode: string;
  calls: number;
  succeeded: number;
  failed: number;
  mockCalls?: number;
  successRate: number | null;
}

export interface ModelUsageRow {
  modelEntryId: number;
  displayName?: string | null;
  providerName?: string | null;
  calls: number;
  succeeded: number;
  failed: number;
  knownTokens?: number | null;
  totalTokens?: number | null;
  usageMissingCalls?: number;
}

export interface EvaluationPoint {
  date: string;
  reports: number;
  cases: number;
  passed: number;
  passRate: number | null;
}

export interface SourceBlock<T> {
  available: boolean;
  reason?: string;
}

/** 来源级容错：仅显式 available=false 视为不可用（缺块=未失败，按空数据呈现，不冒充错误）。 */
export function sourceAvailable(block: unknown): boolean {
  if (typeof block === "object" && block !== null)
    return (block as SourceBlock<unknown>).available !== false;
  return true;
}

export function sourceReason(block: unknown): string {
  const reason = (block as SourceBlock<unknown> | null)?.reason;
  return typeof reason === "string" && reason ? reason : "统计来源暂不可用";
}

/** 模型条目展示名：优先 displayName，缺省回退 "#条目ID"（计量台账主键）。 */
export function modelEntryLabel(row: ModelUsageRow): string {
  const name = String(row.displayName ?? "").trim();
  return name || `#${row.modelEntryId}`;
}

/** token 展示：totalTokens 缺失（含未知用量回执）如实标"待计量"，只给已知情。 */
export function modelTokenLabel(row: ModelUsageRow): string {
  if (row.totalTokens != null) return Number(row.totalTokens).toLocaleString("zh-CN");
  const known = row.knownTokens != null ? Number(row.knownTokens) : 0;
  return `${known.toLocaleString("zh-CN")}（待计量 ${Number(row.usageMissingCalls) || 0} 次）`;
}

// ── ⑤确认处理时效：确认中心 counts + 审计配对推导 ─────────────────────────────

export interface ConfirmationCounts {
  publishReview?: number;
  highRisk?: number;
  planConfirmation?: number;
  draftMemory?: number;
}

/** 四类确认的展示口径（与确认中心角标四类一一对应）。 */
export const CONFIRMATION_TYPES: Array<{
  key: keyof ConfirmationCounts;
  label: string;
  hint: string;
}> = [
  { key: "publishReview", label: "发布评审", hint: "配置发布候选待评审" },
  { key: "highRisk", label: "高风险确认", hint: "运行中人工确认节点" },
  { key: "planConfirmation", label: "计划确认", hint: "PLAN_READY 任务待确认修订" },
  { key: "draftMemory", label: "草稿记忆", hint: "共享层/本人草稿记忆条目" },
];

export interface ConfirmationStat {
  key: keyof ConfirmationCounts;
  label: string;
  hint: string;
  /** 当前存量待办（确认中心 counts；来源不可用时为 null） */
  pending: number | null;
  /** 窗口内完成配对数（审计推导可得性如实呈现） */
  paired: number | null;
  /** 平均处理时长（分钟，一位小数）；无配对事实=null */
  averageMinutes: number | null;
}

interface AuditPairRow {
  runId?: string | null;
  type?: string | null;
  payload?: unknown;
  createdAt?: string | null;
}

function payloadText(row: AuditPairRow): string {
  return typeof row.payload === "string" ? row.payload : "";
}

function payloadValue(row: AuditPairRow, key: string): string {
  try {
    const parsed = JSON.parse(payloadText(row));
    const value = parsed?.[key];
    return value == null ? "" : String(value);
  } catch {
    return "";
  }
}

/**
 * 审计配对推导（卡面"counts+审计推导"）：高风险确认（inline approval）在审计流中有
 * APPROVAL_RECORDED（首次投票记录=受理时刻）与 APPROVAL_DONE（完成时刻）事件，按
 * runId+nodeInstanceId 配对取平均处理时长。其余三类确认的受理/完成事实不在 run 审计流中
 * （发布评审走 app 配置发布、计划确认/草稿记忆走任务与记忆域），如实返回 paired=null，
 * 不用猜测值冒充。counts 不可达（如 OPERATOR 无确认中心权限）时 pending=null。
 */
export function confirmationStats(
  counts: ConfirmationCounts | null | undefined,
  auditRows: AuditPairRow[],
  now: number = Date.now(),
): ConfirmationStat[] {
  // 配对：DONE 按 runId+nodeInstanceId 建索引，RECORDED 找首个早于 DONE 的记录。
  const doneByKey = new Map<string, number>();
  for (const row of auditRows) {
    if (row.type !== "APPROVAL_DONE") continue;
    const node = payloadValue(row, "nodeInstanceId");
    if (!node) continue;
    const time = Date.parse(String(row.createdAt ?? "").replace(/(\.\d{3})\d+/, "$1"));
    if (Number.isFinite(time)) doneByKey.set(`${row.runId ?? ""}\u0000${node}`, time);
  }
  const firstRecorded = new Map<string, number>();
  for (const row of auditRows) {
    if (row.type !== "APPROVAL_RECORDED") continue;
    const node = payloadValue(row, "nodeInstanceId");
    if (!node) continue;
    const key = `${row.runId ?? ""}\u0000${node}`;
    if (doneByKey.has(key) && !firstRecorded.has(key)) {
      const time = Date.parse(String(row.createdAt ?? "").replace(/(\.\d{3})\d+/, "$1"));
      if (Number.isFinite(time) && time <= (doneByKey.get(key) as number))
        firstRecorded.set(key, time);
    }
  }
  const durations: number[] = [];
  for (const [key, done] of doneByKey) {
    const start = firstRecorded.get(key);
    if (start != null && done >= start && done - start <= now) durations.push(done - start);
  }
  const averageMinutes =
    durations.length === 0
      ? null
      : Math.round(
          (durations.reduce((sum, value) => sum + value, 0) / durations.length / 60000) * 10,
        ) / 10;
  return CONFIRMATION_TYPES.map((type) => ({
    key: type.key,
    label: type.label,
    hint: type.hint,
    pending:
      counts && typeof counts[type.key] === "number" ? (counts[type.key] as number) : null,
    // 只有高风险确认有可配对审计事实；其余类型如实标不可推导。
    paired: type.key === "highRisk" ? durations.length : null,
    averageMinutes: type.key === "highRisk" ? averageMinutes : null,
  }));
}

/** 时长展示：分钟（<1h）或小时一位小数；null="—"。 */
export function durationLabel(minutes: number | null): string {
  if (minutes == null) return "—";
  if (minutes < 60) return `${minutes} 分钟`;
  return `${Math.round((minutes / 60) * 10) / 10} 小时`;
}
