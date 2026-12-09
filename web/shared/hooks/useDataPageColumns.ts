import { ref, watch } from "vue";

/**
 * U08（台账 v1.185 列表页规范 V2）：列显隐配置——齿轮弹层选择，偏好存 localStorage
 * 按"页面键"隔离（规范 §2 列维度：关键列 locked 不可隐藏）。
 *
 * 用法（U03 复审 D1 修正：状态由页面持有）：
 *   const columnCtx = useDataPageColumns(columnDefs, "apps");
 *   页面列 `v-if="columnCtx.colVisible('key')"`；DataPage 传 `:column-ctx="columnCtx"`（齿轮渲染/切换）。
 * 原设计（DataPage 内 provide、页面 inject）在 Vue 中不成立——组件无法 inject 自己 provide 的值，
 * 页面作为父级同样拿不到子组件的 provide，齿轮弹层恒空（走查缺陷 D1）。
 * localStorage 不可用（SSR/node 测试环境）时静默退化为会话内状态。
 */

export interface DataPageColumnDef {
  /** 列标识（与页面 el-table-column 的 v-if 键一致） */
  key: string;
  /** 列名（齿轮弹层显示，中文） */
  label: string;
  /** 关键列（名称/状态/时间/操作）：不可隐藏（规范"关键列固定"） */
  locked?: boolean;
}

export interface DataPageColumnsContext {
  /** 列清单（齿轮渲染与页面 v-if 同源） */
  defs: DataPageColumnDef[];
  /** 列是否可见（偏好外的兜底=可见） */
  colVisible(key: string): boolean;
  /** 切换显隐（locked 列忽略） */
  toggleColumn(key: string): void;
  /** 恢复默认（全部显示） */
  resetColumns(): void;
}

function readStored(storageKey: string, validKeys: Set<string>): string[] {
  try {
    if (typeof localStorage === "undefined") return [];
    const raw = localStorage.getItem(storageKey);
    const parsed: unknown = raw ? JSON.parse(raw) : [];
    if (!Array.isArray(parsed)) return [];
    // 只保留仍登记的列键（列清单演进后旧偏好自动失效）
    return parsed.filter((item): item is string => typeof item === "string" && validKeys.has(item));
  } catch {
    return [];
  }
}

function persist(storageKey: string, value: string[]) {
  try {
    if (typeof localStorage !== "undefined") localStorage.setItem(storageKey, JSON.stringify(value));
  } catch {
    /* 持久化失败不阻断（隐私模式等），仅当会话内偏好 */
  }
}

/** 由页面调用：以列清单+页面键创建列显隐上下文（localStorage 持久化，跨刷新保持）。 */
export function useDataPageColumns(defs: DataPageColumnDef[], storageKey: string): DataPageColumnsContext {
  const id = `u08:cols:${storageKey}`;
  const validKeys = new Set(defs.map((def) => def.key));
  const hidden = ref<string[]>(readStored(id, validKeys));
  watch(hidden, (value) => persist(id, [...value]), { deep: true });
  const colVisible = (key: string) => !hidden.value.includes(key);
  function toggleColumn(key: string) {
    const def = defs.find((item) => item.key === key);
    if (!def || def.locked) return;
    hidden.value = hidden.value.includes(key)
      ? hidden.value.filter((item) => item !== key)
      : [...hidden.value, key];
  }
  function resetColumns() {
    hidden.value = [];
  }
  return { defs, colVisible, toggleColumn, resetColumns };
}
