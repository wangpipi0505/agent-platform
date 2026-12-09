// U04：QuickBuildWizard 恢复草稿路径的真实 SFC 挂载测试（wizard-draft 同款自编译挂载）。
// 覆盖：恢复条出现 → 恢复后 step/表单回放、el-steps active 同步、预览自动重解析（沿用草稿勾选）。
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
  for (let index = 0; index < 12; index++) {
    await Promise.resolve();
    await Vue.nextTick();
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

const vueCache = new Map<string, any>();
function loadVue(path: string): any {
  const cached = vueCache.get(path);
  if (cached) return cached;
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

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");

// —— 可控假 API：按 (method, path 正则) 记录调用并返回夹具 ——
const apiCalls: Array<{ path: string; method: string; body: any }> = [];
const PREVIEW_OPERATIONS = [
  {
    operationId: "listDevices", method: "GET", path: "/devices", supported: true, diagnostics: [],
    inputSchema: { type: "object", properties: { region: { type: "string" } } },
    outputSchema: { type: "object", properties: { devices: { type: "array" } } },
  },
  {
    operationId: "getDeviceStatus", method: "GET", path: "/devices/{id}", supported: true, diagnostics: [],
    inputSchema: { type: "object", properties: { id: { type: "string" } } },
    outputSchema: { type: "object", properties: { status: { type: "string" } } },
  },
];
function fakeApiModule() {
  const call = async (path: string, method = "GET", body?: unknown) => {
    apiCalls.push({ path, method, body });
    if (path === "/admin/skills/import-openapi/preview" && method === "POST") {
      return { operations: PREVIEW_OPERATIONS, warnings: [], documentSha256: "c".repeat(64) };
    }
    if (path === "/admin/skills" && method === "GET") return [];
    throw new Error("意外请求：" + method + " " + path);
  };
  const auth = {
    token: "test-token",
    roles: ["ADMIN", "EDITOR"],
    generation: 1,
    can: () => true,
    user: { principalId: "tester" },
    snapshot: () => ({ signal: undefined, current: () => true }),
  };
  return { useApi: () => call, useAuth: () => auth };
}
function fakeElementPlus() {
  const toast = () => {};
  return { ElMessage: { success: toast, error: toast, warning: toast, info: toast } };
}
function fakeDict() {
  return { dictValue: () => "草稿", dictOptions: () => [] };
}

function loadRequire(id: string, dir: string): unknown {
  if (id === "vue") return Vue;
  if (id === "element-plus") return fakeElementPlus();
  const resolved = id.startsWith(".") ? resolve(dir, id) : id;
  if (resolved.startsWith(resolve(ROOT, "shared/api"))) return fakeApiModule();
  if (resolved.startsWith(resolve(ROOT, "shared/dict"))) return fakeDict();
  if (id.startsWith(".")) {
    if (readFileSyncSafe(resolved) && resolved.endsWith(".vue")) return { default: loadVue(resolved) };
    if (readFileSyncSafe(resolved + ".vue")) return { default: loadVue(resolved + ".vue") };
    if (readFileSyncSafe(resolved) && resolved.endsWith(".ts")) return loadTs(resolved);
    if (readFileSyncSafe(resolved + ".ts")) return loadTs(resolved + ".ts");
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
    setText: (n: FakeNode, text: string) => { n.text = text; },
    setElementText: (n: FakeNode, text: string) => { n.text = text; n.children = []; },
    patchProp: (n: FakeNode, key: string, _prev: unknown, value: unknown) => { n.props[key] = value; },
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
      if (!parent) return null;
      const index = parent.children.indexOf(n);
      return index >= 0 ? parent.children[index + 1] ?? null : null;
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

// node 测试环境无 localStorage：内存桩。
const store = new Map<string, string>();
beforeEach(() => {
  store.clear();
  apiCalls.length = 0;
  vi.stubGlobal("localStorage", {
    getItem: (key: string) => store.get(key) ?? null,
    setItem: (key: string, value: string) => void store.set(key, value),
    removeItem: (key: string) => void store.delete(key),
  });
});

function mountWizard() {
  const wizard = loadVue(resolve(ROOT, "admin/src/pages/quick-build/QuickBuildWizard.vue"));
  const root = node("root");
  const app = Vue.createRenderer<FakeNode, FakeNode>(rendererOptions()).createApp({ render: () => Vue.h(wizard, {}) });
  app.config.warnHandler = () => {};
  const instance = app.mount(root).$ as unknown as { subTree: { component: { setupState: any } } };
  cleanup.push(() => app.unmount());
  return { state: instance.subTree.component!.setupState as any, root };
}

describe("QuickBuildWizard 草稿恢复（U04 状态与续接）", () => {
  it("恢复后 step 与表单回放，el-steps active 同步，预览自动重解析并沿用草稿勾选", async () => {
    const sha = "d".repeat(64);
    const restored = {
      document: '{"openapi":"3.0.3","paths":{}}',
      baseUrl: "https://devices-fixture.example.com",
      documentSha256: sha,
      selectedOps: ["listDevices", "getDeviceStatus"],
      forms: [
        { operationId: "listDevices", code: "list_devices", name: "查询设备台账列表", errorsConfirmed: true },
        { operationId: "getDeviceStatus", code: "get_device_status", name: "查询设备运行状态", errorsConfirmed: true },
      ],
      createdDrafts: [],
      app: { code: "devices-assistant", name: "设备助手", description: "" },
      modelEntryId: "entry-1",
      businessNotes: "",
      promptScope: "INLINE",
      promptContent: "",
      promptName: "",
      promptTemplateCode: "",
      promptProvenance: "",
      boundSkills: [],
      datasetVersion: "",
      skeleton: [],
      credentialBiz: "",
      allowedOriginsText: "",
    };
    store.set("draft:quick-build-wizard", JSON.stringify({ draftRev: 1, savedAt: "2026-12-09T21:00:00.000Z", value: { value: restored, step: 2 } }));
    const { state, root } = mountWizard();
    await flush();
    // 恢复条出现（向导 onMounted 读到草稿）。
    expect(flatten(root).some((item) => item.props["data-test"] === "wizard-draft-bar")).toBe(true);
    const apply = buttonByText(root, "恢复草稿");
    (apply!.props.onClick as () => void)();
    await flush();
    // 状态回放：步骤与契约卡同步恢复。
    expect(state.step).toBe(2);
    expect(state.value.forms).toHaveLength(2);
    expect(state.value.baseUrl).toBe("https://devices-fixture.example.com");
    // el-steps 的 active 与恢复步同步（浏览器走查中发现的chrome不同步问题在此锁死）。
    const stepsNode = flatten(root).find((item) => item.type === "el-steps");
    expect(stepsNode?.props.active).toBe(2);
    // 预览自动重解析：调用 preview 并沿用草稿勾选（去掉未支持项后保持原顺序）。
    const previewCall = apiCalls.find((call) => call.path === "/admin/skills/import-openapi/preview");
    expect(previewCall?.method).toBe("POST");
    expect(state.value.selectedOps).toEqual(["listDevices", "getDeviceStatus"]);
    expect(state.value.documentSha256).toBe("c".repeat(64));
    // 恢复后草稿条消失。
    expect(flatten(root).some((item) => item.props["data-test"] === "wizard-draft-bar")).toBe(false);
  });

  it("空向导不误报恢复条；完成后 clearDraft 清空存储由 Wizard 承接（既有契约复用）", async () => {
    const { root } = mountWizard();
    await flush();
    expect(flatten(root).some((item) => item.props["data-test"] === "wizard-draft-bar")).toBe(false);
    expect(store.has("draft:quick-build-wizard")).toBe(false);
  });
});
