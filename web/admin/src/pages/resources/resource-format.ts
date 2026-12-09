// U16（台账 v1.185）：状态标签唯一权威收编到 shared/dict.ts 的 resource.status 域——
// 本模块只保留原调用口径（statusLabels 常量不再散落；未知值兜底原值 + dict 层 console.warn）。
import { dictValue } from "../../../../shared/dict";

export const statusLabel = (value?: string) =>
  dictValue("resource.status", value);

/** Display service timestamps in the operator's timezone instead of raw ISO UTC. */
export function displayTime(value: unknown) {
  if (!value) return "—";
  const date = new Date(String(value));
  return Number.isNaN(date.getTime())
    ? "—"
    : new Intl.DateTimeFormat("zh-CN", {
        year: "numeric",
        month: "2-digit",
        day: "2-digit",
        hour: "2-digit",
        minute: "2-digit",
        hour12: false,
        timeZone: "Asia/Shanghai",
      }).format(date);
}

export function evalPassText(row: any) {
  const results = Array.isArray(row?.results) ? row.results : [];
  if (!results.length) return "—";
  return `${results.filter((item: any) => item.passed).length}/${results.length}`;
}
