import { nextTick } from "vue";
import { describe, expect, it, beforeEach, vi } from "vitest";
import { useDataPageColumns } from "../shared/hooks/useDataPageColumns";

// node 测试环境无 localStorage：内存桩（hook 对不可用环境本就静默退化，此处显式供桩验证读写逻辑）
const store = new Map<string, string>();
vi.stubGlobal("localStorage", {
  getItem: (k: string) => store.get(k) ?? null,
  setItem: (k: string, v: string) => void store.set(k, v),
});

const defs = [
  { key: "identity", label: "名称 / 编码", locked: true },
  { key: "status", label: "状态", locked: true },
  { key: "version", label: "当前版本" },
  { key: "type", label: "类型" },
];

describe("useDataPageColumns（U03 复审 D1 修正：页面持有状态）", () => {
  beforeEach(() => {
    store.clear();
    vi.unstubAllGlobals();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => void store.set(k, v),
    });
  });

  it("默认全部可见（locked 列亦可见但不可切换）", () => {
    const ctx = useDataPageColumns(defs, "t1");
    expect(ctx.colVisible("identity")).toBe(true);
    expect(ctx.colVisible("version")).toBe(true);
    ctx.toggleColumn("identity"); // locked：忽略
    expect(ctx.colVisible("identity")).toBe(true);
  });

  it("切换后持久化到 localStorage（刷新保持的机制基础）", async () => {
    const ctx = useDataPageColumns(defs, "t2");
    ctx.toggleColumn("version");
    await nextTick(); // watch 异步 flush
    expect(ctx.colVisible("version")).toBe(false);
    expect(JSON.parse(localStorage.getItem("u08:cols:t2")!)).toEqual(["version"]);
    // 新建上下文（模拟刷新）后偏好仍在
    const ctx2 = useDataPageColumns(defs, "t2");
    expect(ctx2.colVisible("version")).toBe(false);
  });

  it("resetColumns 恢复全部显示并清空持久化", async () => {
    const ctx = useDataPageColumns(defs, "t3");
    ctx.toggleColumn("type");
    await nextTick();
    expect(ctx.colVisible("type")).toBe(false);
    ctx.resetColumns();
    await nextTick();
    expect(ctx.colVisible("type")).toBe(true);
    expect(localStorage.getItem("u08:cols:t3")).toBe("[]");
  });

  it("列清单演进后旧偏好键自动失效（validKeys 过滤）", () => {
    localStorage.setItem("u08:cols:t4", JSON.stringify(["version", "removed-col"]));
    const ctx = useDataPageColumns(defs, "t4");
    expect(ctx.colVisible("version")).toBe(false); // 仍登记的键保持偏好
    expect(ctx.colVisible("type")).toBe(true); // removed-col 已不在列清单，偏好失效
  });
});
