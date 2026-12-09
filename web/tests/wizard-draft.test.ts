// U07-04：Wizard 组件——el-steps 步骤导航 + localStorage 草稿自动保存/恢复（含步骤位置）
// + 放弃草稿显式入口 + 完成前导航。真实 SFC（script+template 全编译）挂载。
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { compileScript, compileTemplate, parse } from "@vue/compiler-sfc";
import ts from "typescript";
import * as Vue from "vue";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const cleanup: (() => void)[] = [];
afterEach(() => {
  cleanup.splice(0).forEach((close) => close());
  vi.unstubAllGlobals();
});

async function flush() {
  for (let index = 0; index < 10; index++) {
    await Promise.resolve();
    await Vue.nextTick();
  }
}

function fsPath(url: URL): string {
  return fileURLToPath(url);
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

const vueCache = new Map<string, any>();
function loadVue(path: string): any {
  const cached = vueCache.get(path);
  if (cached) return cached;
  // 占位先入缓存（递归自引用持同一引用），编译完成后就地补齐。
  const component: any = { render: () => null };
  vueCache.set(path, component);
  const source = readFileSync(path, "utf8");
  const { descriptor, errors } = parse(source, { filename: path });
  expect(errors, path).toEqual([]);
  const compiled = compileScript(descriptor, { id: path });
  const code = ts.transpileModule(compiled.content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const dir = dirname(path);
  const exports: Record<string, unknown> = {};
  new Function("require", "exports", code)((id: string) => loadRequire(id, dir), exports);
  const compiledComponent: any = (exports as any).default;
  for (const key of Object.keys(compiledComponent)) component[key] = (compiledComponent as any)[key];
  if (descriptor.template?.content) {
    const template = compileTemplate({
      source: descriptor.template.content,
      filename: path,
      id: path,
      compilerOptions: { bindingMetadata: (compiled as any).bindings },
    });
    const templateCode = ts.transpileModule(template.code, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
    const templateExports: Record<string, unknown> = {};
    new Function("require", "exports", templateCode)((id: string) => loadRequire(id, dir), templateExports);
    component.render = (templateExports as any).render;
  }
  return component;
}

function loadRequire(id: string, dir: string): unknown {
  if (id === "vue") return Vue;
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

interface FakeNode {
  type: unknown;
  text: string;
  props: Record<string, unknown>;
  children: FakeNode[];
}
const node = (type: string): FakeNode => ({ type, text: "", props: {}, children: [] });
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
function flatten(root: FakeNode): FakeNode[] {
  return [root, ...root.children.flatMap((child) => flatten(child))];
}
function textOf(root: FakeNode): string {
  return root.text + root.children.map(textOf).join("");
}
function buttonByText(root: FakeNode, text: string): FakeNode | undefined {
  return flatten(root).find((item) => item.type === "el-button" && textOf(item).includes(text));
}
function byTest(root: FakeNode, test: string): FakeNode | undefined {
  return flatten(root).find((item) => item.props["data-test"] === test);
}

// node 测试环境无 localStorage：内存桩（读写语义一致；每用例重建，避免跨用例泄漏）。
const store = new Map<string, string>();
beforeEach(() => {
  store.clear();
  vi.stubGlobal("localStorage", {
    getItem: (key: string) => store.get(key) ?? null,
    setItem: (key: string, value: string) => void store.set(key, value),
    removeItem: (key: string) => void store.delete(key),
  });
});

const STEPS = [
  { key: "basic", title: "基本信息" },
  { key: "detail", title: "详细配置" },
  { key: "review", title: "检查提交" },
];

function mountWizard(props: Record<string, unknown>, handlers: Record<string, (payload?: unknown) => void> = {}) {
  const wizard = loadVue(fsPath(new URL("../shared/components/Wizard.vue", import.meta.url)));
  const input = Vue.reactive(JSON.parse(JSON.stringify(props))) as any;
  for (const [event, handler] of Object.entries(handlers)) input[`on${event.charAt(0).toUpperCase()}${event.slice(1)}`] = handler;
  input["onUpdate:step"] = (step: number) => {
    input.step = step;
  };
  const root = node("root");
  const app = Vue.createRenderer<FakeNode, FakeNode>(rendererOptions()).createApp({ render: () => Vue.h(wizard, input) });
  app.config.warnHandler = () => {};
  const instance = app.mount(root).$ as unknown as { subTree: { component: { setupState: any } } };
  cleanup.push(() => app.unmount());
  return { state: instance.subTree.component!.setupState as any, input, root };
}

describe("Wizard（U07-04 草稿恢复 + 步骤导航）", () => {
  it("值与步骤变化自动写入 localStorage 草稿（含步骤位置）", async () => {
    const { input } = mountWizard({ steps: STEPS, step: 0, modelValue: { name: "" }, draftKey: "u07-wizard", draftRev: 1 });
    await flush();
    // 第 0 步且值未变化时不产生草稿（空向导不提示恢复）。
    expect(store.has("draft:u07-wizard")).toBe(false);
    input.modelValue.name = "已填写";
    await flush();
    expect(store.has("draft:u07-wizard")).toBe(true);
    // drafts.ts 信封：{draftRev, savedAt, value}；向导在 value 里存 {value, step}。
    const envelope = JSON.parse(store.get("draft:u07-wizard")!);
    expect(envelope.value.value).toEqual({ name: "已填写" });
    expect(envelope.value.step).toBe(0);
    input.step = 1;
    await flush();
    expect(JSON.parse(store.get("draft:u07-wizard")!).value.step).toBe(1);
  });

  it("刷新后恢复条出现：恢复到第 2 步且数据完整；放弃草稿有显式入口且清空存储", async () => {
    // 模拟此前会话：填到 3 步向导的第 2 步后中断（drafts.ts 信封形状：{draftRev, savedAt, value:{value, step}}）。
    store.set(
      "draft:u07-wizard",
      JSON.stringify({ draftRev: 1, savedAt: "2026-12-09T21:00:00.000Z", value: { value: { name: "半成品", level: 2 }, step: 1 } }),
    );
    const restored: unknown[] = [];
    const { root } = mountWizard(
      { steps: STEPS, step: 0, modelValue: { name: "" }, draftKey: "u07-wizard", draftRev: 1 },
      { restore: (payload: unknown) => restored.push(payload) },
    );
    await flush();
    const bar = byTest(root, "wizard-draft-bar");
    expect(bar, "恢复草稿条应出现").toBeDefined();
    expect(textOf(bar!)).toContain("第 2 步");
    const apply = buttonByText(root, "恢复草稿");
    (apply!.props.onClick as () => void)();
    await flush();
    expect(restored).toEqual([{ value: { name: "半成品", level: 2 }, step: 1 }]);
    // 恢复后草稿条消失。
    expect(byTest(root, "wizard-draft-bar")).toBeUndefined();

    // 第二个实例：放弃草稿 → localStorage 移除且条消失。
    store.set("draft:u07-wizard", JSON.stringify({ draftRev: 1, savedAt: "2026-12-09T21:30:00.000Z", value: { value: { name: "x" }, step: 1 } }));
    const { root: root2 } = mountWizard({ steps: STEPS, step: 0, modelValue: { name: "" }, draftKey: "u07-wizard", draftRev: 1 });
    await flush();
    const discard = buttonByText(root2, "放弃草稿");
    (discard!.props.onClick as () => void)();
    await flush();
    expect(store.has("draft:u07-wizard")).toBe(false);
    expect(byTest(root2, "wizard-draft-bar")).toBeUndefined();
  });

  it("导航按钮：上一步/下一步/完成按步骤位置切换事件", async () => {
    const events: string[] = [];
    const { input, root } = mountWizard(
      { steps: STEPS, step: 0, modelValue: {}, draftKey: "u07-nav", draftRev: 1 },
      { next: () => events.push("next"), prev: () => events.push("prev"), finish: () => events.push("finish") },
    );
    await flush();
    // 第一步：上一步禁用；有下一步；无完成按钮。
    expect((buttonByText(root, "上一步")!.props.disabled as boolean)).toBe(true);
    expect(buttonByText(root, "下一步")).toBeDefined();
    expect(buttonByText(root, "确认提交")).toBeUndefined();
    (buttonByText(root, "下一步")!.props.onClick as () => void)();
    expect(events).toEqual(["next"]);
    // 最后一步：出现完成按钮（finishText 定制）。
    input.step = 2;
    await flush();
    const finish = buttonByText(root, "确认提交");
    expect(finish).toBeDefined();
    (finish!.props.onClick as () => void)();
    expect(events).toEqual(["next", "finish"]);
    input.step = 1;
    await flush();
    (buttonByText(root, "上一步")!.props.onClick as () => void)();
    expect(events).toEqual(["next", "finish", "prev"]);
  });

  it("步骤指示渲染全部标题（el-steps，标题走 title 属性）", async () => {
    const { root } = mountWizard({ steps: STEPS, step: 0, modelValue: {} });
    await flush();
    const stepTitles = flatten(root).filter((item) => item.type === "el-step").map((item) => String(item.props.title));
    expect(stepTitles).toEqual(STEPS.map((step) => step.title));
  });
});
