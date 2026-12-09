// U16（台账 v1.185）：状态标签唯一权威收编到 shared/dict.ts 的 resource.status 域——
// 本模块只保留原调用口径（statusLabels 常量不再散落；未知值兜底原值 + dict 层 console.warn）。
import { dictValue } from "../../../../shared/dict";

export const statusLabel = (value?: string) =>
  dictValue("resource.status", value);

/**
 * Display service timestamps in the operator's timezone instead of raw ISO UTC.
 * U08（列表页规范 V2）：时间列统一 YYYY-MM-DD HH:mm；悬浮原值由调用方在
 * 时间单元格上加 :title="原始值" 承接（相对时间 hover 原值口径）。
 * 时区沿用既有口径（Asia/Shanghai），仅格式收敛。
 */
export function displayTime(value: unknown) {
  if (!value) return "—";
  const date = new Date(String(value));
  if (Number.isNaN(date.getTime())) return "—";
  const parts = new Intl.DateTimeFormat("zh-CN", {
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
    timeZone: "Asia/Shanghai",
  }).formatToParts(date);
  const pick = (type: string) => parts.find((part) => part.type === type)?.value ?? "";
  return `${pick("year")}-${pick("month")}-${pick("day")} ${pick("hour")}:${pick("minute")}`;
}

/** U08（列表页规范 V2）：空值统一"—"占位——文本列直接绑定本函数。 */
export function dashText(value: unknown): string {
  if (value === null || value === undefined) return "—";
  const text = String(value).trim();
  return text === "" ? "—" : text;
}

export function evalPassText(row: any) {
  const results = Array.isArray(row?.results) ? row.results : [];
  if (!results.length) return "—";
  return `${results.filter((item: any) => item.passed).length}/${results.length}`;
}
