import { readFileSync } from "node:fs";
import { expect, it } from "vitest";
import {
  preparePromptTemplate,
  promptStarter,
  promptTrialInputs,
  withPromptVariables,
} from "../admin/src/pages/resources/prompt-template-form";

it("generates an editable starter for each purpose using the user's normal conversation input", () => {
  const qa = promptStarter("reference_qa");
  expect(qa.content).toContain("资料");
  expect(promptStarter("summary").content).toContain("摘要");
  expect(promptStarter("extract").content).toContain("JSON");
  expect(qa.content).not.toContain("{{");
});

it("adds unique placeholders in order without changing existing types or defaults", () => {
  const current = [{ name: "limit", type: "integer", required: false, defaultValue: 0 }] as const;
  const result = withPromptVariables("{{ topic }} {{limit}} {{topic}} {{items}}", current);
  expect(result).toEqual([
    current[0],
    { name: "topic", type: "string", required: true },
    { name: "items", type: "string", required: true },
  ]);
});

it("validates creation and keeps body formatting and typed variable declarations", () => {
  const draft = { code: "  report_v1  ", name: " 摘要 ", content: "内容 {{ subject }}\n", variables: [] };
  expect(preparePromptTemplate(draft)).toEqual({
    code: "report_v1", name: "摘要", content: draft.content,
    variables: [{ name: "subject", type: "string", required: true }],
  });
  expect(() => preparePromptTemplate({ ...draft, code: "1wrong" })).toThrow("以英文字母开头");
  expect(() => preparePromptTemplate({ ...draft, name: " " })).toThrow("请填写模板名称");
  expect(() => preparePromptTemplate({ ...draft, content: "{{wrong.name}}" })).toThrow("变量写法无效");
  expect(() => preparePromptTemplate({ ...draft, variables: [
    { name: "p", type: "string", required: true },
    { name: "p", type: "string", required: true },
  ] })).toThrow("重复");
});

it("provides valid examples for trial inputs and retains falsy defaults", () => {
  expect(promptTrialInputs([
    { name: "label", type: "string" },
    { name: "limit", type: "integer", defaultValue: 0 },
    { name: "enabled", type: "boolean", defaultValue: false },
    { name: "info", type: "object" },
    { name: "files", type: "array" },
  ])).toEqual({ label: "示例文本", limit: 0, enabled: false, info: {}, files: [] });
});

it("wires list details and creation to the existing template lifecycle", () => {
  const screen = readFileSync(new URL("../admin/src/pages/PromptTemplatesPage.vue", import.meta.url), "utf8");
  const form = readFileSync(new URL("../admin/src/pages/resources/CreatePromptTemplateDialog.vue", import.meta.url), "utf8");
  expect(screen).toContain('kind="template"');
  expect(screen).toContain("preparePromptTemplate(form.value)");
  expect(form).toContain("生成初稿");
  expect(form).toContain("识别正文变量");
});
