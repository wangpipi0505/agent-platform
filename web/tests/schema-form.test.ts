// U07-02/U07-03：SchemaForm 组件测试。
// 六维契约覆盖（类型/枚举/必填/嵌套/数组/文件）——真实 SFC（script+template 全编译）+
// 真实递归组件树，逐控件驱动后断言生成的 JSON 与手写样例等价（toEqual）；源码模式
// 双向同步——非法 JSON 就地报错且不污染表单，修正后表单重建，错误行定位。
// element-plus 以未解析元素渲染（属性可断言，同 planning-ui 口径）；codemirror 以
// 行为兼容桩替换（CodeMirror 视图在 node 测试环境无 DOM 宿主）。
import { readFileSync } from "node:fs";
import { CHAT_CONFIG_SCHEMA } from "../admin/src/chat-config-schema";
import { createRequire } from "node:module";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { compileScript, compileTemplate, parse } from "@vue/compiler-sfc";
import ts from "typescript";
import * as Vue from "vue";
import { afterEach, describe, expect, it, vi } from "vitest";

const cleanup: (() => void)[] = [];
afterEach(() => {
  cleanup.splice(0).forEach((close) => close());
  vi.unstubAllGlobals();
});

async function flush() {
  for (let index = 0; index < 12; index++) {
    await Promise.resolve();
    await Vue.nextTick();
  }
}

function fsPath(url: URL): string {
  return fileURLToPath(url);
}

// —— SFC 加载器：script（compileScript）+ template（compileTemplate + bindingMetadata），
//    与 @vitejs/plugin-vue 同一编译语义；样式不编译。 ——
const vueCache = new Map<string, any>();
function loadVue(path: string): any {
  const cached = vueCache.get(path);
  if (cached) return cached;
  // 占位对象先入缓存：递归自引用（SchemaFields→SchemaFields）拿到同一对象引用，
  // 编译完成后就地补齐——递归引用因此指向真实组件。
  const component: any = { render: () => null };
  vueCache.set(path, component);
  const source = readFileSync(path, "utf8");
  const { descriptor, errors } = parse(source, { filename: path });
  expect(errors, path).toEqual([]);
  const compiled = compileScript(descriptor, { id: path });
  const code = ts.transpileModule(compiled.content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const dir = dirname(path);
  const exports: Record<string, unknown> = {};
  new Function("require", "exports", code)((id: string) => loadRequire(id, dir), exports);
  const compiledComponent: any = (exports as any).default;
  for (const key of Object.keys(compiledComponent)) (component as any)[key] = (compiledComponent as any)[key];
  if (descriptor.template?.content) {
    const template = compileTemplate({
      source: descriptor.template.content,
      filename: path,
      id: path,
      compilerOptions: { bindingMetadata: (compiled as any).bindings },
    });
    const templateCode = ts.transpileModule(template.code, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    }).outputText;
    const templateExports: Record<string, unknown> = {};
    new Function("require", "exports", templateCode)((id: string) => loadRequire(id, dir), templateExports);
    component.render = (templateExports as any).render;
  }
  return component;
}

function loadRequire(id: string, dir: string): unknown {
  if (id === "vue") return Vue;
  if (id.includes("element-plus")) return { ElMessage: { success() {}, error() {} } };
  if (id.includes("codemirror") || id.includes("@codemirror")) return codemirrorStub();
  if (id.startsWith(".")) {
    const target = resolve(dir, id);
    if (target.endsWith(".vue")) return { default: loadVue(target) };
    if (readFileSyncSafe(target + ".vue")) return { default: loadVue(target + ".vue") };
    if (readFileSyncSafe(target) && target.endsWith(".ts")) return loadTs(target);
    if (readFileSyncSafe(target + ".ts")) return loadTs(target + ".ts");
  }
  return createRequire(import.meta.url)(id);
}

function readFileSyncSafe(path: string): boolean {
  try {
    readFileSync(path);
    return true;
  } catch {
    return false;
  }
}

const tsCache = new Map<string, Record<string, unknown>>();
function loadTs(path: string): Record<string, unknown> {
  const cached = tsCache.get(path);
  if (cached) return cached;
  const source = readFileSync(path, "utf8");
  const code = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const loaded: { exports: Record<string, unknown> } = { exports: {} };
  tsCache.set(path, loaded.exports);
  const dir = dirname(path);
  new Function("require", "exports", code)((id: string) => loadRequire(id, dir), loaded.exports);
  return loaded.exports;
}

/** node 测试环境的 CodeMirror 行为桩：无 DOM 宿主，保留 state/dispatch 接口形状。 */
function codemirrorStub() {
  const docStub = { toString: () => "", length: 0, lines: 1, line: () => ({ from: 0, to: 0 }) };
  class EditorViewStub {
    static of = (value: unknown) => value;
    static theme = () => [];
    static updateListener = { of: (value: unknown) => value };
    static scrollIntoView = () => ({});
    state = { doc: docStub };
    constructor(_config: unknown) {}
    dispatch() {}
    destroy() {}
    focus() {}
  }
  return { EditorView: EditorViewStub, basicSetup: [], EditorState: {} };
}

// —— 伪 DOM 树遍历（planning-ui 同口径：element-plus 组件作为未解析元素渲染） ——
interface FakeNode {
  type: unknown;
  text: string;
  props: Record<string, unknown>;
  children: FakeNode[];
}
const node = (type: string): FakeNode => ({ type, text: "", props: {}, children: [] });
const renderer = Vue.createRenderer<FakeNode, FakeNode>({
  createElement: (type) => node(type),
  createText: (text) => ({ ...node("text"), text }),
  createComment: () => node("comment"),
  setText: (n, text) => {
    n.text = text;
  },
  setElementText: (n, text) => {
    n.text = text;
    n.children = [];
  },
  patchProp: (n, key, _prev, value) => {
    n.props[key] = value;
  },
  insert: (n, parent, anchor) => {
    const currentParent = (n as any).parent as FakeNode | null;
    if (currentParent) currentParent.children.splice(currentParent.children.indexOf(n), 1);
    (n as any).parent = parent;
    const index = anchor ? parent.children.indexOf(anchor) : -1;
    parent.children.splice(index < 0 ? parent.children.length : index, 0, n);
  },
  remove: (n) => {
    const parent = (n as any).parent as FakeNode | null;
    if (parent) parent.children.splice(parent.children.indexOf(n), 1);
  },
  parentNode: (n) => (n as any).parent ?? null,
  nextSibling: (n) => {
    const parent = (n as any).parent as FakeNode | null;
    return parent ? (parent.children[parent.children.indexOf(n) + 1] ?? null) : null;
  },
});
function flatten(root: FakeNode): FakeNode[] {
  return [root, ...root.children.flatMap((child) => flatten(child))];
}
function textOf(root: FakeNode): string {
  return root.text + root.children.map(textOf).join("");
}
function byLabel(root: FakeNode, label: string): FakeNode | undefined {
  return flatten(root).find((item) => item.props["aria-label"] === label);
}
function buttonByText(root: FakeNode, text: string): FakeNode | undefined {
  return flatten(root).find((item) => item.type === "el-button" && textOf(item).includes(text));
}

/** 挂真实 SchemaForm（含子组件树），v-model 走响应式 props。 */
function mountSchemaForm(props: Record<string, unknown>) {
  const schemaForm = loadVue(fsPath(new URL("../shared/components/SchemaForm.vue", import.meta.url)));
  const input = Vue.reactive(JSON.parse(JSON.stringify(props))) as any;
  input["onUpdate:modelValue"] = (value: unknown) => {
    input.modelValue = value;
  };
  const root = node("root");
  const app = Vue.createRenderer<FakeNode, FakeNode>(rendererOptions()).createApp({ render: () => Vue.h(schemaForm, input) });
  app.config.warnHandler = () => {};
  const instance = app.mount(root).$ as unknown as { subTree: { component: { setupState: any } } };
  cleanup.push(() => app.unmount());
  return { state: instance.subTree.component!.setupState as any, input, root };
}

function rendererOptions(): any {
  return {
    createElement: (type: string) => node(type),
    createText: (text: string) => ({ ...node("text"), text }),
    createComment: () => node("comment"),
    setText: (n: FakeNode, text: string) => {
      n.text = text;
    },
    setElementText: (n: FakeNode, text: string) => {
      n.text = text;
      n.children = [];
    },
    patchProp: (n: FakeNode, key: string, _prev: unknown, value: unknown) => {
      n.props[key] = value;
    },
    insert: (n: FakeNode, parent: FakeNode, anchor: FakeNode | null) => {
      const currentParent = (n as any).parent as FakeNode | null;
      if (currentParent) currentParent.children.splice(currentParent.children.indexOf(n), 1);
      (n as any).parent = parent;
      const index = anchor ? parent.children.indexOf(anchor) : -1;
      parent.children.splice(index < 0 ? parent.children.length : index, 0, n);
    },
    remove: (n: FakeNode) => {
      const parent = (n as any).parent as FakeNode | null;
      if (parent) parent.children.splice(parent.children.indexOf(n), 1);
    },
    parentNode: (n: FakeNode) => (n as any).parent ?? null,
    nextSibling: (n: FakeNode) => {
      const parent = (n as any).parent as FakeNode | null;
      return parent ? (parent.children[parent.children.indexOf(n) + 1] ?? null) : null;
    },
  };
}

// —— U07-02：六维契约（GSA 技能契约风格样例） ——
const CONTRACT_SCHEMA = {
  type: "object",
  properties: {
    region: { type: "string", title: "区域", description: "观测区域编码。", maxLength: 32 },
    mode: { type: "string", enum: ["REALTIME", "BATCH"], title: "执行模式" },
    resolution: { type: "integer", minimum: 1, maximum: 100, title: "分辨率" },
    enabled: { type: "boolean", title: "启用" },
    window: {
      type: "object",
      title: "时间窗",
      properties: { start: { type: "string", title: "开始" }, end: { type: "string", title: "结束" } },
      required: ["start"],
    },
    tags: { type: "array", title: "标签", items: { type: "string" } },
    report: { type: "string", format: "binary", title: "报告文件" },
  },
  required: ["region", "mode"],
};

const HANDWRITTEN = {
  region: "NR-01",
  mode: "REALTIME",
  resolution: 5,
  enabled: false,
  window: { start: "2026-12-10T09:00:00+08:00", end: "2026-12-10T11:00:00+08:00" },
  tags: ["sar", "urgent"],
  report: "artifact-123",
};

describe("SchemaForm 数据模式（U07-02 六维契约）", () => {
  it("类型/枚举/必填/嵌套/数组/文件六类字段全部表单化：控件逐一驱动后生成 JSON 与手写样例等价", async () => {
    const { input, root } = mountSchemaForm({ schema: CONTRACT_SCHEMA, modelValue: {} });
    await flush();
    // string（文本）
    const region = byLabel(root, "region");
    expect(region, "string 控件（region）应渲染").toBeDefined();
    (region!.props["onUpdate:modelValue"] as (v: unknown) => void)(HANDWRITTEN.region);
    await flush();
    // enum（下拉）
    const mode = byLabel(root, "mode");
    expect(mode, "enum 控件（mode）应渲染").toBeDefined();
    (mode!.props["onUpdate:modelValue"] as (v: unknown) => void)("REALTIME");
    await flush();
    // integer（数字）
    const resolution = byLabel(root, "resolution");
    expect(resolution, "number 控件（resolution）应渲染").toBeDefined();
    (resolution!.props["onUpdate:modelValue"] as (v: unknown) => void)(5);
    await flush();
    // boolean（三态开关）
    const enabled = byLabel(root, "enabled");
    expect(enabled, "boolean 控件（enabled）应渲染").toBeDefined();
    (enabled!.props["onUpdate:modelValue"] as (v: unknown) => void)(false);
    await flush();
    // nested（折叠面板递归：window.start / window.end）
    const start = byLabel(root, "window.start");
    expect(start, "嵌套对象字段 window.start 应渲染").toBeDefined();
    (start!.props["onUpdate:modelValue"] as (v: unknown) => void)(HANDWRITTEN.window.start);
    await flush();
    const end = byLabel(root, "window.end");
    expect(end, "嵌套对象字段 window.end 应渲染").toBeDefined();
    (end!.props["onUpdate:modelValue"] as (v: unknown) => void)(HANDWRITTEN.window.end);
    await flush();
    // array（可增删行：添加条目 ×2 → 行控件逐一填写）
    const addFirst = buttonByText(root, "添加条目");
    expect(addFirst, "数组「添加条目」应渲染").toBeDefined();
    (addFirst!.props.onClick as () => void)();
    await flush();
    const tag0 = byLabel(root, "tags.0");
    expect(tag0, "数组行控件 tags.0 应渲染").toBeDefined();
    (tag0!.props["onUpdate:modelValue"] as (v: unknown) => void)("sar");
    await flush();
    const addSecond = buttonByText(root, "添加条目");
    (addSecond!.props.onClick as () => void)();
    await flush();
    const tag1 = byLabel(root, "tags.1");
    (tag1!.props["onUpdate:modelValue"] as (v: unknown) => void)("urgent");
    await flush();
    // binary（文件上传控件 + artifactId 回填通道）
    const report = byLabel(root, "report（artifactId）");
    expect(report, "binary 文件控件应渲染").toBeDefined();
    (report!.props["onUpdate:modelValue"] as (v: unknown) => void)("artifact-123");
    await flush();
    expect(input.modelValue).toEqual(HANDWRITTEN);
  });

  it("必填/枚举/长度校验就地显示（ajv 2020 + 中文文案，validate 返回逐路径错误）", async () => {
    const { state, input } = mountSchemaForm({ schema: CONTRACT_SCHEMA, modelValue: {} });
    expect(await state.validate()).toBe(false);
    const errors = state.errorsMap as Record<string, string>;
    expect(errors["region"]).toContain("缺少必填字段 region");
    expect(errors["mode"]).toContain("缺少必填字段 mode");
    (state.draft as Record<string, unknown>).mode = "WRONG";
    await state.validate();
    expect((state.errorsMap as Record<string, string>)["mode"]).toContain("枚举");
    (state.draft as Record<string, unknown>).region = "x".repeat(40);
    await state.validate();
    expect((state.errorsMap as Record<string, string>)["region"]).toContain("长度超过上限");
    (state.draft as Record<string, unknown>).region = HANDWRITTEN.region;
    (state.draft as Record<string, unknown>).mode = "REALTIME";
    expect(await state.validate()).toBe(true);
    expect(Object.keys(state.errorsMap as Record<string, string>)).toHaveLength(0);
    expect(input.modelValue).toEqual({ region: HANDWRITTEN.region, mode: "REALTIME" });
  });

  it("方言归一：type 数组含 null 与 nullable:true 都接受 null；透传键不丢失", async () => {
    const pageA = mountSchemaForm({ schema: { type: "object", properties: { note: { type: ["string", "null"] } } }, modelValue: { note: null } });
    expect(await pageA.state.validate()).toBe(true);
    const pageB = mountSchemaForm({ schema: { type: "object", properties: { note: { type: "string", nullable: true } } }, modelValue: { note: null } });
    expect(await pageB.state.validate()).toBe(true);
    const pageC = mountSchemaForm({ schema: { type: "object", properties: { keep: { type: "string" } } }, modelValue: { keep: "a", legacyFlag: true } });
    await flush();
    expect((pageC.input.modelValue as Record<string, unknown>).legacyFlag).toBe(true);
    (pageC.state.draft as Record<string, unknown>).legacyExtra = "x";
    await flush();
    expect(pageC.input.modelValue).toEqual({ keep: "a", legacyFlag: true, legacyExtra: "x" });
  });
});

describe("SchemaForm 源码模式（U07-03 双向同步）", () => {
  it("对话完整配置接受模型下拉产生的正整数 ID，拒绝无效值并保留上次合法配置", async () => {
    const { state, input } = mountSchemaForm({ schema: CHAT_CONFIG_SCHEMA, modelValue: {} });
    state.sourceOpen = true;
    await flush();
    const config = { modelBinding: { modelEntryId: 7 } };
    state.onSourceInput(JSON.stringify(config));
    await flush();
    expect(state.sourceError).toBeNull();
    expect(input.modelValue).toEqual(config);
    for (const modelEntryId of ["7", 0, 1.5]) {
      state.onSourceInput(JSON.stringify({ modelBinding: { modelEntryId } }));
      await flush();
      expect(state.sourceError?.text).toContain("modelBinding.modelEntryId");
      expect(state.sourceError?.text).not.toContain("当前为");
      expect(input.modelValue).toEqual(config);
    }
  });

  it("表单改 → 源码刷新；非法 JSON → 就地报错且不污染表单；修正后表单重建", async () => {
    const { state, input } = mountSchemaForm({ schema: CONTRACT_SCHEMA, modelValue: { region: "R0" } });
    await flush();
    // 表单改 → 源码随之更新（打开源码即见当前表单值）。
    (state.draft as Record<string, unknown>).region = "R1";
    await flush();
    state.sourceOpen = true;
    await flush();
    expect(String(state.sourceText)).toContain('"region": "R1"');
    // 非法 JSON：就地报错 + 行号定位，draft/modelValue 不被污染。
    state.onSourceInput('{\n  "region": "R2",\n}');
    await flush();
    const sourceError = state.sourceError as { text: string; line?: number } | null;
    expect(sourceError).not.toBeNull();
    expect(sourceError!.text).toContain("JSON 解析失败");
    expect(sourceError!.line).toBeGreaterThan(0);
    expect((input.modelValue as Record<string, unknown>).region).toBe("R1");
    // 修正（合法 JSON）→ 表单重建。
    state.onSourceInput(JSON.stringify({ region: "R2", mode: "BATCH" }, null, 2));
    await flush();
    expect(state.sourceError).toBeNull();
    expect(input.modelValue).toEqual({ region: "R2", mode: "BATCH" });
  });

  it("源码合法但违反 Schema：报首条 ajv 错误并定位行号，不回写表单", async () => {
    const { state, input } = mountSchemaForm({ schema: CONTRACT_SCHEMA, modelValue: {} });
    state.sourceOpen = true;
    await flush();
    state.onSourceInput('{\n  "region": 7\n}');
    const sourceError = state.sourceError as { text: string; line?: number } | null;
    expect(sourceError).not.toBeNull();
    expect(sourceError!.text).toContain("region");
    expect(sourceError!.line).toBe(2);
    expect(input.modelValue).toEqual({});
  });

  it("Schema 编辑模式：根非对象在源码模式拒绝；合法后表单重建（process 契约通道）", async () => {
    const { state, input } = mountSchemaForm({
      schemaEdit: true,
      modelValue: { type: "object", properties: { command: { type: "array", items: { type: "string" } } } },
    });
    state.sourceOpen = true;
    await flush();
    state.onSourceInput('["not-an-object"]');
    const sourceError = state.sourceError as { text: string; line?: number } | null;
    expect(sourceError).not.toBeNull();
    expect(sourceError!.text).toContain("根节点必须是 JSON 对象");
    expect((input.modelValue as Record<string, unknown>).type).toBe("object");
    state.onSourceInput(
      JSON.stringify({ type: "object", properties: { command: { type: "array", items: { type: "string" } } }, required: ["command"] }),
    );
    await flush();
    expect(state.sourceError).toBeNull();
    expect(input.modelValue).toHaveProperty("required", ["command"]);
  });

  it("Schema 编辑模式：添加属性经「添加属性」通道生效且校验通过", async () => {
    const { input, root, state } = mountSchemaForm({ schemaEdit: true, modelValue: { type: "object", properties: {} } });
    await flush();
    const addProperty = buttonByText(root, "添加属性");
    expect(addProperty, "「添加属性」应渲染").toBeDefined();
    (addProperty!.props.onClick as () => void)();
    await flush();
    expect(Object.keys((input.modelValue as any).properties)).toHaveLength(1);
    expect(await state.validate()).toBe(true);
  });
});

describe("schema-form-json 纯函数层", () => {
  it("normalizeType：type 数组/nullable/形状推断三种来源收敛", async () => {
    const helpers = (await loadTs(fsPath(new URL("../shared/schema-form-json.ts", import.meta.url)))) as any;
    expect(helpers.normalizeType({ type: ["string", "null"] })).toEqual({ type: "string", nullable: true, inferred: false });
    expect(helpers.normalizeType({ type: "string", nullable: true })).toEqual({ type: "string", nullable: true, inferred: false });
    expect(helpers.normalizeType({ properties: {} })).toMatchObject({ type: "object" });
    expect(helpers.normalizeType({ items: { type: "string" } })).toMatchObject({ type: "array" });
    expect(helpers.normalizeType({})).toMatchObject({ type: "string" });
  });

  it("locateParseError/locatePointer：源码错误行定位到具体行", async () => {
    const helpers = (await loadTs(fsPath(new URL("../shared/schema-form-json.ts", import.meta.url)))) as any;
    const text = '{\n  "a": 1,\n  "b": ,\n}';
    expect(helpers.locateParseError(text, "Unexpected token , in JSON at position 15")).toMatchObject({ line: 3 });
    expect(helpers.locatePointer(JSON.stringify({ a: { b: [1, 2] } }, null, 2), "/a/b/1")).toMatchObject({ line: 4 });
    expect(helpers.locatePointer("{}", "/missing")).toBeUndefined();
  });
});
