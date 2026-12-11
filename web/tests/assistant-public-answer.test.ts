import { describe, expect, it } from "vitest";
import { publicAnswerText } from "../shared/answer-html";

describe("普通正文的可显示投影", () => {
  it("保留业务号、换行和缩进，移出相邻的技术字段", () => {
    const text = "申请号 000132 已受理。traceId: internal-777，明天可查看。\n\n    return 132";
    expect(publicAnswerText(text)).toBe("申请号 000132 已受理。明天可查看。\n\n    return 132");
  });
  it("隐藏技术租户和主体标识，保留自然语言可见范围", () => {
    expect(publicAnswerText('{"tenantId":"tenant-only","principalId":"connector-only","数量":2}')).toBe('{\n  "数量": 2\n}');
    expect(publicAnswerText("当前租户有 2 条可见申请。")).toBe("当前租户有 2 条可见申请。");
    expect(publicAnswerText("租户为 local-v12。仅统计接入账号可见范围。")).toBe("仅统计接入账号可见范围。");
  });
  it("技术字段分片不提前显示，保留已确认文本", () => {
    for (const end of ["tra", "traceId:", "traceId: sec", "traceId: secret"]) {
      expect(publicAnswerText("已确认。\n" + end, true)).toBe("已确认。\n");
    }
  });
  it("在业务正文中说明实际回执的环境、成功与核验边界", () => {
    const raw = "调用状态：SUCCEEDED。externalTruth 为 NOT_ASSESSED，producerEnvironment 为 DEMO。";
    expect(publicAnswerText(raw)).toBe("调用状态为成功。尚未独立核验，数据来自演示环境。");
    expect(publicAnswerText("订单 DEMO-19 状态未登记")).toBe("订单 DEMO-19 状态未登记");
  });
  it("流式结构化片段只在完整解析后展示允许的字段", () => {
    const prefix = "共有 2 份资料。\n";
    const fragment = '~~~json\n{\n  "actualModel": {\n    "provider": "sample-only",\n';
    expect(publicAnswerText(prefix + fragment, true)).toBe(prefix);
    const finished = prefix + fragment + '    "count": 1},\n  "资料数量": 2\n}\n~~~';
    expect(publicAnswerText(finished)).not.toContain("sample-only");
    expect(publicAnswerText(finished)).toContain("资料数量");
    expect(publicAnswerText(prefix + fragment)).not.toContain("sample-only");
  });
  it("元数据表中只保留申请相关列，保留转义竖线与编号", () => {
    const safe = publicAnswerText("|申请号|traceId|说明|\n|---|---|---|\n|0001|hidden|A\\|B|");
    expect(safe).toBe("|申请号|说明|\n|---|---|\n|0001|A\\|B|");
  });
  it("从工具说明中移出实现名称、跟踪字段，保留业务句子和括号", () => {
    const output = "数据来自平台只读工具 `demo-query-items` 的返回值（traceId: 4812a746-6f89-4bed-a215-c7546bd180f2），数量为 0。";
    expect(publicAnswerText(output)).toBe("数据来自平台只读工具的返回值，数量为 0。");
    expect(publicAnswerText("核对来源与 traceId，保留申请号 00132。")).toBe("核对来源，保留申请号 00132。");
    expect(publicAnswerText("草稿或任务编号：task-39d2，申请号 00132")).not.toContain("task-39d2");
  });
  it("未收到分隔行时不闪现内部表头", () => {
    expect(publicAnswerText("|申请号|traceId|\n|---",true)).not.toContain("traceId");
  });
  it("业务操作自动分配的幂等引用不出现在正文", () => {
    const automatic = "aiop_" + "7".repeat(48);
    expect(publicAnswerText("申请 00135 已提交。" + automatic)).toBe("申请 00135 已提交。");
  });
  it("JSON 中移除嵌套技术数据并保留业务数据", () => {
    const safe = publicAnswerText('{"申请号":"0009","usage":{"totalTokens":99},"extra":{"taskId":"hidden","数量":0}}');
    expect(JSON.parse(safe)).toEqual({"申请号":"0009",extra:{"数量":0}});
  });
});