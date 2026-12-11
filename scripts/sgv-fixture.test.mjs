import test from "node:test";
import assert from "node:assert/strict";
import {route, summary} from "./sgv-fixture.mjs";

const tools = new Set(["sgv-submit","sgv-targets","sgv-status","sgv-downlink"]);
const interval = "2026-01-01T00:00:00Z 至 2026-01-01T01:00:00Z";
test("不推测写入意图、缺失参数或权限", () => {
  for (const q of ["提交规划","不要提交规划 观测星 1 目标 2 "+interval,"取消任务","查询状态 ../x","计算观测 观测星 1 目标 2 "+interval])
    assert.ok(route(q,tools).reply);
});
test("按本轮问题传递站星参数和任务号", () => {
  const get = q => JSON.parse(route(q,tools).call.function.arguments);
  assert.deepEqual(get("计算站星窗口 卫星 2 站 5 "+interval).body.links,[{satelliteId:2,stationId:"5"}]);
  assert.deepEqual(get("查询任务状态 abc-12"),{taskId:"abc-12"});
  assert.equal(route("查一下目录里的目标列表",tools).call.function.name,"sgv-targets");
});
test("失败不能报告成功，零值来自回执", () => {
  assert.match(summary("sgv-targets",{status:"SUCCEEDED",structured:{total:0,targets:[]}}),/0/);
  assert.doesNotMatch(summary("sgv-submit",{status:"FAILED",structured:{taskId:"fake"}}),/fake/);
});

test("记录主键按字符串传递，共同观测必须提供不同观测星", () => {
  const available = new Set(["sgv-detail","sgv-joint"]);
  const id = "2131071680613519362";
  assert.deepEqual(JSON.parse(route("查询规划记录 "+id,available).call.function.arguments),{id});
  assert.ok(route("计算共同观测 观测星 1,1 目标 2 "+interval,available).reply);
  const r = route("计算共同观测 观测星 1,3 目标 2 "+interval,available);
  assert.deepEqual(JSON.parse(r.call.function.arguments).body.observationConstraints,[{satelliteIds:[1,3],minDurationSec:0}]);
});
test("可见弧段分开列出，不把首尾跨度当作累计可见时长", () => {
  const best = {visibleArcCount:2,visibleDurationSec:7,totalSkippedPairs:0,
    finalVisibleWindow:{durationSeconds:10},visibleSatellites:[{satelliteId:"1",payloadResults:[{
      targets:[{targetId:"2",visibleArcs:[{durationSeconds:3},{durationSeconds:4}]}]
    }]}]};
  const reply = summary("sgv-window",{status:"SUCCEEDED",structured:{payloadResults:[{payloadType:"SPACE",best}]}});
  assert.match(reply,/累计可见 7 秒/);
  assert.match(reply,/"durationSeconds":3/);
  assert.match(reply,/"durationSeconds":4/);
  assert.doesNotMatch(reply,/"durationSeconds":10/);
});
