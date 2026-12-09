/**
 * U17 用量条纯函数层：TaskCard 用量条文案与折算的唯一实现（测试锚 tests/u17-usage.test.ts）。
 * 数据源=engine 任务详情 detail.usage 只读投影；键名口径=E2 实测回执形状（2026-12-10，ubatch-pg
 * engine.model_invocation.response->'usage' 为 promptTokens/completionTokens/totalTokens，
 * 投影以 SQL 别名 camelCase 直投，contextWindow 经 actualModel.modelEntryId 关联 model.entry.context_window）。
 */

/** detail.usage 投影形状（contextWindow 缺席=模型注册表无窗口或调用无回执，前端不显示占用%）。 */
export type UsageProjection = {
  inputTokens: number;
  outputTokens: number;
  invocations: number;
  contextWindow?: number | null;
};

/** 投影值守卫：usage 缺席或字段非数值（无模型调用/旧数据）时返回 null（用量条不显示）。 */
export function usageOf(task: unknown): UsageProjection | null {
  const u = (task as { usage?: unknown } | null)?.usage;
  if (!u || typeof u !== "object") return null;
  const r = u as Record<string, unknown>;
  if (typeof r.inputTokens !== "number" || typeof r.outputTokens !== "number") return null;
  return {
    inputTokens: r.inputTokens,
    outputTokens: r.outputTokens,
    invocations: typeof r.invocations === "number" ? r.invocations : 0,
    contextWindow: typeof r.contextWindow === "number" ? r.contextWindow : null,
  };
}

/** 用量条主文案：`↑入 tk · ↓出 tk`。 */
export function formatUsageText(u: UsageProjection): string {
  return `↑${u.inputTokens} tk · ↓${u.outputTokens} tk`;
}

/** 速度折算：输出 token ÷ 任务时长（轮询模型非流式，秒级取整至少 1）；起止时间不可解析时为空。 */
export function formatUsageSpeed(u: UsageProjection, startedAtIso: string, endedMs: number): string {
  const started = Date.parse(startedAtIso);
  if (!Number.isFinite(started) || !Number.isFinite(endedMs) || endedMs <= started) return "";
  const seconds = Math.max(1, Math.round((endedMs - started) / 1000));
  return `≈${Math.max(1, Math.round(u.outputTokens / seconds))} tk/s`;
}

/** 上下文占用%：(输入+输出)÷上下文窗口 百分比取整（>100% 如实显示=超窗事实）；窗口缺席或 ≤0 时为空。 */
export function formatUsageContext(u: UsageProjection): string {
  if (!u.contextWindow || u.contextWindow <= 0) return "";
  return `上下文 ${Math.round(((u.inputTokens + u.outputTokens) / u.contextWindow) * 100)}%`;
}
