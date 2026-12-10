import {
  formatUsageContext, formatUsageSpeed, formatUsageText, usageOf, type UsageProjection,
} from "../../shared/usage-format";

/** 恢复历史和实时终态都按 runId 记账，重复读取不会叠加。缺少权威投影时不估算。 */
export function recordUsage(
  totals: Map<string, UsageProjection>,
  runId: string,
  snapshot: { usage?: unknown; createdAt?: string; updatedAt?: string },
) {
  const usage = usageOf(snapshot);
  if (!usage || usage.invocations < 1) return null;
  totals.set(runId, usage);
  const turn = [
    formatUsageText(usage),
    formatUsageSpeed(usage, snapshot.createdAt ?? "", Date.parse(snapshot.updatedAt ?? "")),
    formatUsageContext(usage),
  ].filter(Boolean).join(" · ");
  let input = 0, output = 0;
  for (const item of totals.values()) {
    input += item.inputTokens;
    output += item.outputTokens;
  }
  return { turn, session: `本次会话 ↑${input} tk · ↓${output} tk · ${totals.size} 轮` };
}
