import test from "node:test";
import assert from "node:assert/strict";
import { copyConfig, verifyUsage, checkCandidate } from "./copy-v03.mjs";

const source = { promptSource: "DIRECT", systemPrompt: "测试", maxTurns: 200, modelBinding: { providerCode: "demo" } };
test("保留源提示词与上下文，按目标租户重绑，不修改原对象", () => {
  const config = copyConfig(source, 4);
  assert.equal(config.systemPrompt, source.systemPrompt);
  assert.equal(config.context.maxTurns, 200);
  assert.deepEqual(config.modelBinding, { modelEntryId: 4 });
  assert.equal(source.modelBinding.providerCode, "demo");
});
test("拒绝未经核对的跨租户引用和不合法模型", () => {
  assert.throws(() => copyConfig({ ...source, skillRefs: [{code:"other"}] }, 4));
  assert.throws(() => copyConfig(source, 0));
});
test("预检必须与评测的候选及报告一致", () => {
  const pre = { passed:true, draftRev:2, candidateSha256:"abc", evalReportId:3 };
  checkCandidate(pre, pre, 3);
  for (const change of [{passed:false},{draftRev:4},{candidateSha256:"other"},{evalReportId:5}])
    assert.throws(() => checkCandidate({...pre,...change},pre,3));
});
test("非成功、无调用和缺失用量均不得销号", () => {
  const task = {state:"SUCCEEDED",usage:{inputTokens:5,outputTokens:1,invocations:1,contextWindow:8192}};
  verifyUsage(task);
  assert.throws(() => verifyUsage({...task,state:"FAILED"}));
  assert.throws(() => verifyUsage({...task,usage:{...task.usage,invocations:0}}));
  assert.throws(() => verifyUsage({...task,usage:{}}));
});
