import { expect, it } from "vitest";
import { recordUsage } from "../assistant.js/src/usage";

it("formats verified run totals and counts each restored or observed run once", () => {
  const totals = new Map();
  const run = {
    createdAt: "2026-12-10T00:00:00Z", updatedAt: "2026-12-10T00:00:04Z",
    usage: { inputTokens: 20, outputTokens: 16, contextWindow: 100, invocations: 2 },
  };
  expect(recordUsage(totals, "r1", run)).toEqual({
    turn: "↑20 tk · ↓16 tk · ≈4 tk/s · 上下文 36%",
    session: "本次会话 ↑20 tk · ↓16 tk · 1 轮",
  });
  recordUsage(totals, "r1", run);
  expect(recordUsage(totals, "r2", { usage: { inputTokens: 3, outputTokens: 2, invocations: 1 } })).toEqual({
    turn: "↑3 tk · ↓2 tk", session: "本次会话 ↑23 tk · ↓18 tk · 2 轮",
  });
  expect(recordUsage(totals, "missing", {})).toBeNull();
  expect(totals.size).toBe(2);
});
