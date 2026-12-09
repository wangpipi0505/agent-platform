import { describe, expect, it } from "vitest";
import {
  formatUsageContext,
  formatUsageSpeed,
  formatUsageText,
  usageOf,
  type UsageProjection,
} from "../shared/usage-format";

/**
 * U17 判据取证（U17-01/02 数字可对账）：投影形状=E2 实测（2026-12-10，ubatch-pg）——
 * r_8019…轮回执 usage={totalTokens:21103, promptTokens:20079, completionTokens:1024}，
 * actualModel.modelEntryId=13 → model.entry.context_window=65536；投影别名 camelCase 直投。
 */
const real: UsageProjection = {
  inputTokens: 20079,
  outputTokens: 1024,
  invocations: 1,
  contextWindow: 65536,
};

describe("U17 用量条纯函数（usage-format）", () => {
  it("usageOf 守卫：null/缺字段/非数值不显示，合法投影透传并补齐缺省", () => {
    expect(usageOf(null)).toBeNull();
    expect(usageOf(undefined)).toBeNull();
    expect(usageOf({})).toBeNull();
    expect(usageOf({ usage: null })).toBeNull();
    expect(usageOf({ usage: { inputTokens: "1", outputTokens: 2 } })).toBeNull();
    expect(usageOf({ usage: real })).toEqual({ ...real });
    expect(usageOf({ usage: { inputTokens: 1, outputTokens: 2 } })).toEqual({
      inputTokens: 1,
      outputTokens: 2,
      invocations: 0,
      contextWindow: null,
    });
  });

  it("主文案键名锁定 inputTokens/outputTokens（camel 直投契约；E2 实测轮 20079/1024）", () => {
    expect(formatUsageText(real)).toBe("↑20079 tk · ↓1024 tk");
    expect(formatUsageText({ inputTokens: 0, outputTokens: 0, invocations: 0 })).toBe("↑0 tk · ↓0 tk");
  });

  it("速度折算：输出÷任务时长秒级取整至少 1；时长非法或倒挂为空", () => {
    const t0 = "2026-12-10T02:00:00Z";
    expect(formatUsageSpeed(real, t0, Date.parse("2026-12-10T02:00:32Z"))).toBe("≈32 tk/s");
    expect(
      formatUsageSpeed({ ...real, outputTokens: 100 }, t0, Date.parse("2026-12-10T02:00:32Z")),
    ).toBe("≈3 tk/s");
    expect(formatUsageSpeed(real, "not-a-time", Date.now())).toBe("");
    expect(formatUsageSpeed(real, t0, 0)).toBe("");
  });

  it("上下文占用%：(入+出)÷窗口取整；超窗如实显示；窗口缺席或 ≤0 为空", () => {
    expect(formatUsageContext(real)).toBe("上下文 32%"); // 21103/65536=32.2%
    expect(
      formatUsageContext({ inputTokens: 40000, outputTokens: 30000, invocations: 1, contextWindow: 65536 }),
    ).toBe("上下文 107%");
    expect(formatUsageContext({ ...real, contextWindow: null })).toBe("");
    expect(formatUsageContext({ ...real, contextWindow: 0 })).toBe("");
    expect(formatUsageContext({ inputTokens: 1, outputTokens: 2, invocations: 1 })).toBe("");
  });
});
