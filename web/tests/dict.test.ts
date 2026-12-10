// U16（台账 v1.185）：全站中文显示规范——枚举字典化。锁定三条行为：
// 1) 已登记键 → 中文标签（含 title 说明）；2) 漏配键 → 兜底显示原值 + console.warn（判据 U16-05）；
// 3) dictOptions 域遍历生成下拉选项、resource-format.statusLabel 经 dict 收编为唯一映射点。
import { describe, expect, it, vi, afterEach } from "vitest";
import { dict, dictValue, dictEntry, dictHas, dictOptions } from "../shared/dict";
import { reasonCodeText } from "../shared/reason-code-text";
import { statusLabel } from "../admin/src/pages/resources/resource-format";

afterEach(() => {
  vi.restoreAllMocks();
});

describe("dict（U16 全站唯一枚举映射点）", () => {
  it("已登记键返回中文标签，可附 title 说明", () => {
    expect(dict("run.status.RUNNING")).toBe("运行中");
    expect(dict("task.state.WAITING_APPROVAL")).toBe("等待确认");
    expect(dict("app.type.CHAT")).toBe("对话");
    expect(dict("app.type.FLOW")).toBe("流程");
    expect(dict("report.assertion.EXACT")).toBe("严格相等");
    expect(dict("report.attribution.DEPENDENCY_FAILURE")).toBe("依赖侧失败");
    expect(dict("skill.kind.GUIDE")).toBe("引导");
    expect(dict("role.ADMIN")).toBe("管理员");
    expect(dictEntry("errcode.SYS-EGRESS-4031")?.title).toContain("SYS-EGRESS-4031");
  });

  it("漏配键兜底显示原值并 console.warn（判据 U16-05）", () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    expect(dict("run.status.SOME_FUTURE_STATE")).toBe("SOME_FUTURE_STATE");
    expect(warn).toHaveBeenCalledTimes(1);
    expect(warn).toHaveBeenCalledWith("dict missing: run.status.SOME_FUTURE_STATE");
    // 空值是占位而非漏配：返回占位符且不告警
    expect(dict(undefined)).toBe("—");
    expect(dict("")).toBe("—");
    expect(warn).toHaveBeenCalledTimes(1);
  });

  it("dictValue 组合域与值；dictHas/dictEntry 区分未登记", () => {
    expect(dictValue("task.mode", "PLAN")).toBe("规划");
    expect(dictValue("task.mode", "AGENT")).toBe("执行");
    expect(dictValue("task.state", undefined)).toBe("—");
    expect(dictHas("app.type.CHAT")).toBe(true);
    expect(dictHas("app.type.NOPE")).toBe(false);
    expect(dictEntry("app.type.NOPE")).toBeUndefined();
  });

  it("dictOptions 由字典键集合生成下拉选项（U16-02）", () => {
    const runStates = dictOptions("run.status");
    expect(runStates.length).toBeGreaterThanOrEqual(8);
    expect(runStates.map((o) => o.value)).toContain("RUNNING");
    expect(runStates.every((o) => !/[A-Z_]/.test(o.label))).toBe(true); // 标签全中文
    const taskStates = dictOptions("task.state");
    expect(taskStates.map((o) => o.value)).toEqual([
      "ACCEPTED", "QUEUED", "RUNNING", "PLANNING", "PLAN_READY", "WAITING_APPROVAL",
      "WAITING_EXTERNAL", "WAITING_DEPENDENCIES", "WAITING_RECONCILIATION", "NEEDS_INPUT",
      "SUCCEEDED", "FAILED", "CANCELLED",
    ]); // 13 态管道全量
    expect(dictOptions("no.such.domain")).toEqual([]);
  });

  it("reasonCodeText 经 dict 收编后契约不变（R-3 口径回归）", () => {
    expect(reasonCodeText("TASK_DISPATCH_STALE")).toContain("对账留痕");
    expect(reasonCodeText("SOME_FUTURE_CODE")).toBeUndefined();
  });

  it("resource-format.statusLabel 委托 dict：散落映射收编为唯一权威", () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    expect(statusLabel("DRAFT")).toBe("草稿");
    expect(statusLabel("PUBLISHED")).toBe("已发布");
    expect(statusLabel("WAITING_APPROVAL")).toBe("等待确认");
    expect(statusLabel("SOME_FUTURE_STATUS")).toBe("SOME_FUTURE_STATUS"); // 兜底原值
    expect(warn).toHaveBeenCalledWith("dict missing: resource.status.SOME_FUTURE_STATUS");
    expect(statusLabel(undefined)).toBe("—");
  });
});

describe("V-04 页面枚举归入共享字典", () => {
  it.each([
    ["integration.environment", "staging", "预发"],
    ["integration.mode", "L2", "L2 最小前端接入"],
    ["package.binding", "UNRESOLVED", "待解析"],
    ["package.verification", "NOT_EVALUATED", "未评测"],
    ["engine.event", "chunk", "输出增量"],
    ["engine.event", "TOOL_CALL_FINISHED", "工具调用完成"],
  ])("%s 保留原值与展示文案", (domain, value, label) => {
    expect(dictValue(domain, value)).toBe(label);
    expect(dictOptions(domain)).toContainEqual(expect.objectContaining({ value, label }));
  });

  it("未知事件保留含点号的完整原值", () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    expect(dictValue("engine.event", "vendor.new")).toBe("vendor.new");
    expect(warn).toHaveBeenCalledWith("dict missing: engine.event.vendor.new");
  });
});
