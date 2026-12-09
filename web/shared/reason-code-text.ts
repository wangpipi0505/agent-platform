// R-3（台账 §7.6）：错误码前端兜底文案。
// U16 起文案唯一权威收编到 shared/dict.ts 的 errcode.* 域（错误码→中文处置文案），
// 本模块只保留调用口径：已知码给中文兜底；未知码返回 undefined（页面保留 mono 原码
// 展示，不伪造语义）——与 dict 漏配 console.warn 口径一致。
import { dictEntry } from "./dict";

/** 已登记码 → 兜底处置文案；未知码 → undefined（调用方原样展示码值）。 */
export function reasonCodeText(code: string | null | undefined): string | undefined {
  if (typeof code !== "string") return undefined;
  return dictEntry(`errcode.${code.trim()}`)?.label;
}
