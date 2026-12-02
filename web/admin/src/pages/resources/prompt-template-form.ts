export const promptVariableTypes = [
  { value: "string", label: "文本" },
  { value: "integer", label: "整数" },
  { value: "number", label: "数值" },
  { value: "boolean", label: "布尔值" },
  { value: "object", label: "对象" },
  { value: "array", label: "数组" },
] as const;

export type PromptVariable = {
  name: string;
  type: (typeof promptVariableTypes)[number]["value"];
  required: boolean;
  defaultValue?: unknown;
  desc?: string;
};

export interface PromptTemplateForm {
  code: string;
  name: string;
  content: string;
  variables: PromptVariable[];
}

const placeholder = /\{\{[ \t\r\n\f\v]*([A-Za-z_][A-Za-z0-9_]*)[ \t\r\n\f\v]*\}\}/g;
const variableName = /^[A-Za-z_][A-Za-z0-9_]*$/;

export function withPromptVariables(body: string, variables: readonly PromptVariable[]): PromptVariable[] {
  const result = [...variables];
  const known = new Set(variables.map(variable => variable.name.trim()));
  for (const match of body.matchAll(placeholder)) {
    const name = match[1];
    if (known.has(name)) continue;
    result.push({ name, type: "string", required: true });
    known.add(name);
  }
  return result;
}

export function preparePromptTemplate(form: PromptTemplateForm): PromptTemplateForm {
  const code = form.code.trim();
  const name = form.name.trim();
  if (!code) throw new Error("请填写模板编码");
  if (!/^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(code)) {
    throw new Error("模板编码应以英文字母开头，最多 64 个字母、数字、下划线或连字符");
  }
  if (!name) throw new Error("请填写模板名称");
  if (!form.content.trim()) throw new Error("请填写模板内容");
  if (/\{\{|\}\}/.test(form.content.replace(placeholder, ""))) {
    throw new Error("变量写法无效，请使用双花括号和英文变量名");
  }
  const vars = withPromptVariables(form.content, form.variables);
  const names = new Set<string>();
  const variables = vars.map(variable => {
    const name = variable.name.trim();
    if (!variableName.test(name)) throw new Error("变量名应以英文字母或下划线开头");
    if (names.has(name)) throw new Error("变量名重复，请检查变量列表");
    names.add(name);
    return { ...variable, name };
  });
  return { code, name, content: form.content, variables };
}

export function promptTrialInputs(variables: ReadonlyArray<Pick<PromptVariable, "name" | "type" | "defaultValue">>) {
  const samples = { string: "示例文本", integer: 1, number: 1, boolean: true, object: {}, array: [] };
  return Object.fromEntries(variables.map(variable => [
    variable.name, variable.defaultValue ?? samples[variable.type],
  ]));
}
