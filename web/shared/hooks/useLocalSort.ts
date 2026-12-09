import { computed, ref, type Ref } from "vue";

/**
 * U08（台账 v1.185 列表页规范 V2）：时间/计数列本地排序。
 * 配合 el-table 列 `sortable="custom"`：排序变化只改本 hook 状态（不触发请求），
 * 页面把 `sorted` 作为表格数据源；本批保留前端分页数据通道（卡面 §2 分页行）。
 *
 * 排序语义：数值列按数值比较、时间列按时间解析比较、其余字符串 localeCompare；
 * 空值（null/undefined/空串）无论方向恒排最后；排序在副本上进行，不改入参顺序。
 */
export type LocalSortOrder = "ascending" | "descending" | null;

export function useLocalSort<T extends Record<string, unknown>>(
  rows: Ref<T[]>,
  defaultKey = "",
  defaultOrder: LocalSortOrder = null,
) {
  const sortKey = ref(defaultKey);
  const sortOrder = ref<LocalSortOrder>(defaultOrder);

  function compareValue(value: unknown): { num: number | null; time: number | null; text: string } {
    if (typeof value === "number" && Number.isFinite(value)) return { num: value, time: null, text: String(value) };
    if (typeof value === "string" && value.trim() !== "") {
      const time = new Date(value).getTime();
      if (Number.isFinite(time)) return { num: null, time, text: value };
      const num = Number(value);
      if (Number.isFinite(num)) return { num, time: null, text: value };
      return { num: null, time: null, text: value };
    }
    return { num: null, time: null, text: "" };
  }

  const sorted = computed(() => {
    const key = sortKey.value;
    const order = sortOrder.value;
    const source = rows.value;
    if (!key || !order) return source;
    const dir = order === "ascending" ? 1 : -1;
    return [...source].sort((a, b) => {
      const left = compareValue(a[key]);
      const right = compareValue(b[key]);
      const leftEmpty = left.num === null && left.time === null && !left.text;
      const rightEmpty = right.num === null && right.time === null && !right.text;
      if (leftEmpty && rightEmpty) return 0;
      if (leftEmpty) return 1; // 空值恒排最后（与方向无关）
      if (rightEmpty) return -1;
      if (left.num !== null && right.num !== null) return (left.num - right.num) * dir;
      if (left.time !== null && right.time !== null) return (left.time - right.time) * dir;
      return left.text.localeCompare(right.text, "zh-CN") * dir;
    });
  });

  /** el-table @sort-change 直接绑定。 */
  function onSortChange(payload: { prop?: string; order?: LocalSortOrder }) {
    sortKey.value = payload.prop || "";
    sortOrder.value = payload.order ?? null;
  }

  return { sorted, onSortChange, sortKey, sortOrder };
}
