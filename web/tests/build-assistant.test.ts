// U12 内置构建助手入口纯逻辑：入口可见性（agent.build 能力/角色兼容口径）、
// 会话事件折叠（回复/工具调用/审批提示）、轮次请求契约与终态判定。
import { describe, expect, it } from "vitest";
import {
  assistantAppCode,
  emptyReplyCompleted,
  businessAnswer,
  assistantEntryVisible,
  foldAssistantEvents,
  turnRequest,
  turnSettled,
  type AssistantEvent,
} from "../admin/src/build-assistant";

describe("U12 入口可见性（agent.build 能力控制）", () => {
  it("iam capabilities 声明存在时按 agent.build 判定", () => {
    expect(assistantEntryVisible({ roles: [], capabilities: ["agent.build"] })).toBe(true);
    expect(assistantEntryVisible({ roles: ["ADMIN"], capabilities: ["agent.chat"] })).toBe(false);
    expect(assistantEntryVisible({ roles: [], capabilities: [] })).toBe(false);
  });
  it("无 capabilities 声明时按角色兼容口径（ADMIN/BUILDER/EDITOR 可见，USER/OPERATOR/APPROVER 不可见）", () => {
    expect(assistantEntryVisible({ roles: ["ADMIN"] })).toBe(true);
    expect(assistantEntryVisible({ roles: ["BUILDER"] })).toBe(true);
    expect(assistantEntryVisible({ roles: ["EDITOR"] })).toBe(true);
    expect(assistantEntryVisible({ roles: ["USER"] })).toBe(false);
    expect(assistantEntryVisible({ roles: ["OPERATOR"] })).toBe(false);
    expect(assistantEntryVisible({ roles: ["APPROVER"] })).toBe(false);
    expect(assistantEntryVisible(null)).toBe(false);
    expect(assistantEntryVisible({})).toBe(false);
  });
});

describe("U12 会话事件折叠", () => {
  const events: AssistantEvent[] = [
    { seq: 1, type: "turn/start", data: { turn: 1 } },
    { seq: 2, type: "user/message", data: { content: { message: "我想把业务 API 接进来怎么起步" } } },
    {
      seq: 3,
      type: "tool/call",
      data: { callId: "11", name: "ap-get-skill-precheck", args: { code: "ap-demo-skill" } },
    },
    { seq: 4, type: "tool/result", data: { callId: "11" } },
    { seq: 5, type: "assistant/message", data: { content: "预检未过的原因是缺少连接测试证据（来源：ap-get-skill-precheck）" } },
    { seq: 6, type: "turn/end", data: { turn: 1, status: "SUCCEEDED", reason: "completed" } },
  ];

  it("折叠出回复、去重工具调用与终态", () => {
    const view = foldAssistantEvents(events);
    expect(view.reply).toContain("ap-get-skill-precheck");
    expect(view.toolCalls).toEqual([{ callId: "11", name: "ap-get-skill-precheck" }]);
    expect(view.pendingApproval).toBeNull();
    expect(view.error).toBeNull();
    expect(turnSettled(events)).toBe(true);
  });

  it("approval/asked 产生待审批提示且确认前未终结；approval/decided 清除提示", () => {
    const asked: AssistantEvent[] = [
      ...events,
      { seq: 7, type: "turn/start", data: { turn: 2 } },
      {
        seq: 8,
        type: "tool/call",
        data: { callId: "12", name: "ap-create-skill-draft" },
      },
      { seq: 9, type: "approval/asked", data: { callId: "12", roles: ["ADMIN"] } },
    ];
    const pending = foldAssistantEvents(asked);
    expect(pending.reply).toBe("");
    expect(pending.toolCalls).toEqual([{ callId: "12", name: "ap-create-skill-draft" }]);
    expect(pending.pendingApproval).toEqual({ callId: "12", roles: ["ADMIN"] });
    expect(turnSettled(asked)).toBe(false);
    const decided = foldAssistantEvents([
      ...asked,
      { seq: 10, type: "approval/decided", data: { callId: "12", approved: true } },
      { seq: 11, type: "turn/end", data: { turn: 2, status: "SUCCEEDED", reason: "completed" } },
    ]);
    expect(decided.pendingApproval).toBeNull();
    // 实际会话也可能直接收到 tool/result 和 turn/end，没有 approval/decided。
    expect(foldAssistantEvents([...asked, { type: "turn/end", data: { turn: 2, status: "SUCCEEDED" } }]).pendingApproval).toBeNull();
    expect(turnSettled([...asked, { seq: 10, type: "turn/end", data: { turn: 2, status: "SUCCEEDED" } }])).toBe(true);
  });

  it("turn/end 非成功状态折叠为中文错误主文案", () => {
    const view = foldAssistantEvents([
      { seq: 1, type: "turn/start", data: { turn: 1 } },
      { seq: 2, type: "turn/end", data: { turn: 1, status: "FAILED", reason: "error" } },
    ]);
    expect(view.error).toBe("本轮执行失败，可在运行详情查看原因");
  });
});

describe("U12 轮次请求契约", () => {
  it("requestId 唯一且 inputs.message 修剪；过短输入拒绝", () => {
    const a = turnRequest("  平台有哪些应用  ");
    expect(a.inputs.intent).toBe(a.requestId);
    expect(a.inputs.message).toBe("平台有哪些应用");
    expect(a.requestId).toMatch(/^u12-\d+-[0-9a-z]+$/);
    const b = turnRequest("平台有哪些应用");
    expect(b.requestId).not.toBe(a.requestId);
    expect(() => turnRequest("好")).toThrow();
  });
});

it("构建助手缺省沿用内置应用，允许指定合法副本，非法值不发请求", () => {
  expect(assistantAppCode()).toBe("ap-build-assistant");
  expect(assistantAppCode("  ")).toBe("ap-build-assistant");
  expect(assistantAppCode("  build_real-1 ")).toBe("build_real-1");
  expect(assistantAppCode("../other")).toBeNull();
  expect(assistantAppCode("a".repeat(65))).toBeNull();
});

it("模型引用受控工具时展示业务名称，并保留业务申请号", () => {
  expect(businessAnswer("已调用 ap-get-test，申请号 0038；ap-get-testing", {"ap-get-test":"待办查询"}))
    .toBe("已调用 待办查询，申请号 0038；ap-get-testing");
});

it("空正文只在成功终态出现，审批、失败与取消仍显示其自身状态", () => {
  const end = (reason: string): AssistantEvent[] => [{type:"turn/end",data:{turn:1,reason}}];
  expect(emptyReplyCompleted([], "SUCCEEDED")).toBe(true);
  expect(emptyReplyCompleted(end("completed"))).toBe(true);
  for (const status of ["RUNNING","WAITING_APPROVAL","FAILED","CANCELLED"]) expect(emptyReplyCompleted(end("completed"), status)).toBe(false);
  for (const reason of ["aborted","interrupted","error"]) expect(emptyReplyCompleted(end(reason))).toBe(false);
  expect(emptyReplyCompleted([])).toBe(false);
});
