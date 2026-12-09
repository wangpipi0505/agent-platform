import { inject, provide, ref, watch, type InjectionKey, type Ref } from "vue";

/**
 * U08（台账 v1.185 列表页规范 V2）：列显隐配置——齿轮弹层选择，偏好存 localStorage
 * 按"页面键"隔离（规范 §2 列维度：关键列 locked 不可隐藏）。
 *
 * 用法：页面把列清单（key/label/locked）作为 `columns` prop 传给 DataPage 并给
 * `storage-key`；DataPage 内部调用 provideDataPageColumns 建立上下文，页面在
 * setup 里用 useDataPageColumns() 注入，模板列上 `v-if="colVisible('key')"`。
 * 无 provider（详情内嵌表/测试环境）时全部列可见，调用方零成本兜底。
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

interface DataPageColumnsContext {
  defs: DataPageColumnDef[];
  hidden: Ref<string[]>;
}

const DATA_PAGE_COLUMNS_KEY: InjectionKey<DataPageColumnsContext> = Symbol("data-page-columns");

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

/** 由 DataPage 调用：登记列清单并建立注入上下文。 */
export function provideDataPageColumns(defs: DataPageColumnDef[], storageKey: string) {
  const id = `u08:cols:${storageKey}`;
  const validKeys = new Set(defs.map((def) => def.key));
  const hidden = ref(readStored(id, validKeys));
  watch(hidden, (value) => persist(id, [...value]), { deep: true });
  provide(DATA_PAGE_COLUMNS_KEY, { defs, hidden });
}

/** 由页面调用：注入列可见性。无 provider 时全部可见（内嵌表/测试兜底）。 */
export function useDataPageColumns() {
  const ctx = inject(DATA_PAGE_COLUMNS_KEY, null);
  const colVisible = (key: string) => !(ctx?.hidden.value.includes(key) ?? false);
  function toggleColumn(key: string) {
    if (!ctx) return;
    const def = ctx.defs.find((item) => item.key === key);
    if (!def || def.locked) return;
    const next = ctx.hidden.value.includes(key)
      ? ctx.hidden.value.filter((item) => item !== key)
      : [...ctx.hidden.value, key];
    ctx.hidden.value = next;
  }
  /** 恢复默认（全部显示）。 */
  function resetColumns() {
    if (ctx) ctx.hidden.value = [];
  }
  return { defs: ctx?.defs ?? [], colVisible, toggleColumn, resetColumns };
}
