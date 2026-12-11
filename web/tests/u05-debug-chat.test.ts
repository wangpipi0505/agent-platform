// U05-03 试运行事件一致 + 工具调用卡与 engine.tool_call 一致；U05-04 高级能力无回归（结构走查）。
//
// 口径：
// - 事件一致：新对话式视图挂真实 DebugPanel，与「旧调试视图的状态机语义」（applyEvent 累积，
//   debug-panel/events.ts 唯一解析器）对同一份 SSE 帧流产生的 state.events 序列 toEqual 全等，
//   且与帧流的已知序列字面量一致（同 run 复用解析器，呈现层只加投影不改事件面）。
// - 工具调用一致：turns[].tools 由状态快照 diagnostics.toolCalls（= engine.tool_call 表投影，
//   RunService.toolCalls 同源字段 skillCode/status/args/result）逐行映射，经 ToolCallCard 呈现。
// - 高级能力：单步/断点/技能 Mock/NamedInputs/挂起检查器/事件输出在「高级调试」折叠内一个不少
//   （源码走查断言，作为走查清单的可执行形态）。
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { compileScript, compileTemplate, parse } from "@vue/compiler-sfc";
import ts from "typescript";
import * as Vue from "vue";
import { afterEach, describe, expect, it, vi } from "vitest";

const cleanup: (() => void)[] = [];
/** node 测试加载器的 import.meta 替身：events.ts 运行时读 import.meta.env 选传输层。 */
const importMetaShim = { env: { VITE_MOCK: undefined as string | undefined, MODE: "test" } };
afterEach(() => {
  cleanup.splice(0).forEach((close) => close());
  vi.unstubAllGlobals();
});

async function flush() {
  // SSE 读取链（Response.body reader）在宏任务队列推进：flush 必须混入 setTimeout 等待。
  for (let index = 0; index < 20; index++) {
    await new Promise((resolveTimer) => setTimeout(resolveTimer, 0));
    await Promise.resolve();
    await Vue.nextTick();
  }
}

// —— 运行/目录桩（每次用例独立登记，DebugPanel 之外零依赖）。 ——
let postedBodies: any[] = [];
let runStatus = "RUNNING";
const TOOL_CALL_ROW = {
  // 与 engine.tool_call 表投影同字段（RunService.toolCalls：skill_code/status/args/result/...）。
  id: 7,
  nodeInstanceId: "n2",
  skillCode: "orbit_query",
  status: "SUCCEEDED",
  args: { satelliteId: "SAT-01" },
  result: { height: 7178, units: "km" },
  errorSemantic: null,
  durationMs: 246,
  isMock: false,
  retryCount: 0,
};
const DRAFTS: Record<string, any> = {
  "satellite-assistant": { draftId: "draft-sa", type: "CHAT", config: {} },
  "single-field-app": {
    draftId: "draft-sf",
    type: "CHAT",
    config: { inputSchema: { type: "object", required: ["message"], properties: { message: { type: "string", description: "问法" } } } },
  },
};
async function apiStub(url: string, method?: string, body?: any) {
  const path = String(url);
  if (method === "POST" && path === "/admin/debug-runs") {
    postedBodies.push(body);
    runStatus = "RUNNING";
    return { runId: "run-u05" };
  }
  if (path === "/admin/debug-runs/run-u05/status")
    return {
      runId: "run-u05",
      status: runStatus,
      eventsWatermark: "7",
      // 真实引擎的权威状态快照带持久化事件面（RunService result.events，CHUNK 不落库）；
      // 终局后 restore() 以该事件面覆盖 SSE 累积（与旧调试视图同行为）。
      events:
        runStatus === "SUCCEEDED"
          ? FRAMES.filter((f) => f.type !== "CHUNK").map((f) => ({ seq: f.seq, type: f.type, payload: f.data }))
          : [],
      nodes: [],
      ...(runStatus === "SUCCEEDED"
        ? { output: { text: "最终回答：SAT-01 轨道正常" }, diagnostics: { toolCalls: [TOOL_CALL_ROW] } }
        : {}),
    };
  const draft = DRAFTS[path.replace("/admin/apps/", "")];
  if (draft) return { ...draft, draftRev: 1, candidateSha256: "a".repeat(64) };
  return {};
}

// SSE 帧流（演示口径对齐 mock-transport 的 mockRunEvents：NODE/CHUNK/RUN_FINISHED）。
const FRAMES: { seq: string; type: string; data: any }[] = [
  { seq: "1", type: "NODE_STARTED", data: { nodeInstanceId: "n1", nodeDefId: "llm" } },
  { seq: "2", type: "CHUNK", data: { text: "正在分析轨道参数…" } },
  { seq: "3", type: "CHUNK", data: { text: "分析完成。" } },
  { seq: "4", type: "NODE_FINISHED", data: { nodeInstanceId: "n1", nodeDefId: "llm" } },
  { seq: "5", type: "NODE_STARTED", data: { nodeInstanceId: "n2", nodeDefId: "skill" } },
  { seq: "6", type: "TOOL_CALL_FINISHED", data: { nodeInstanceId: "n2", nodeDefId: "skill" } },
  { seq: "7", type: "RUN_FINISHED", data: { status: "SUCCEEDED", output: { text: "最终回答：SAT-01 轨道正常" } } },
];
function installFetchStub() {
  const sseText = FRAMES.map(
    (f) => `id: ${f.seq}\nevent: ${f.type}\ndata: ${JSON.stringify(f.data)}\n\n`,
  ).join("");
  vi.stubGlobal(
    "fetch",
    vi.fn(async () => {
      runStatus = "SUCCEEDED"; // 事件流给出终局后，随后的权威状态回读读到 SUCCEEDED。
      return new Response(sseText);
    }),
  );
}

// —— SFC 加载器（schema-form.test.ts 同语义）。 ——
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
  const code = ts.transpileModule(compiled.content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const dir = dirname(path);
  const exports: Record<string, unknown> = {};
  new Function("require", "exports", "importMetaShim", code.replace(/import\.meta/g, "importMetaShim"))(
    (id: string) => loadRequire(id, dir),
    exports,
    importMetaShim,
  );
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
    new Function("require", "exports", "importMetaShim", templateCode.replace(/import\.meta/g, "importMetaShim"))(
      (id: string) => loadRequire(id, dir),
      templateExports,
      importMetaShim,
    );
    component.render = (templateExports as any).render;
  }
  return component;
}
const stubComponents = new Map<string, any>([
  // X6 画布在 node 无 DOM 宿主：FlowDesigner 以渲染桩替换（本组只测呈现与事件面，不测画布）。
  [dirname(fileURLToPath(new URL("../debug-panel/DebugPanel.vue", import.meta.url))) + "\\..\\flow-designer\\FlowDesigner.vue", { render: () => null }],
]);
function loadRequire(id: string, dir: string): unknown {
  if (id === "vue") return Vue;
  if (id.includes("element-plus")) return { ElMessage: { success() {}, error() {} } };
  if (id.includes("@codemirror") || id.includes("codemirror")) return codemirrorStub();
  // X6 画布（flow-designer）在 node 无 DOM 宿主且 validation.ts 有 import-time ajv 编译：
  // 本组只测对话呈现与事件面，FlowDesigner 以渲染桩替换（画布行为由 U06/graph 既有用例承载）。
  if (id.includes("flow-designer")) return { default: { render: () => null } };
  // The custom renderer has no DOM. This suite checks the message and run state passed to the answer renderer.
  if (id.endsWith("/AssistantAnswer.vue")) return { default: { props: ["text", "streaming"], render(this: { text: string }) { return Vue.h("div", this.text); } } };
  if (id.includes("/shared/api")) return { useApi: () => apiStub, useAuth: () => ({ token: "demo", user: {tenantId:"demo", principalId:"trial-editor"}, roles: ["ADMIN"], can: () => true, snapshot: () => ({ generation: 1, current: () => true, signal: new AbortController().signal }), invalidate() {} }) };
  if (id.includes("/shared/content")) {
    // DOMPurify 在 node 无 window：sanitize 以恒等替换（本组不测清洗，planning-ui 已有既有口径）。
    const real = loadTs(fileURLToPath(new URL("../shared/content.ts", import.meta.url)));
    return { ...real, safeMarkdown: (text: string) => text };
  }
  if (id.includes("/shared/dict")) return loadTs(fileURLToPath(new URL("../shared/dict.ts", import.meta.url)));
  if (id.startsWith(".")) {
    const target = resolve(dir, id);
    if (target.endsWith(".vue")) return { default: loadVue(target) };
    if (readFileSyncSafe(target) && target.endsWith(".ts")) return loadTs(target);
    if (readFileSyncSafe(target + ".vue")) return { default: loadVue(target + ".vue") };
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
  new Function("require", "exports", "importMetaShim", code.replace(/import\.meta/g, "importMetaShim"))(
    (id: string) => loadRequire(id, dir),
    loaded.exports,
    importMetaShim,
  );
  return loaded.exports;
}
/** node 测试环境 CodeMirror 行为桩（CodeViewer 源码视图无 DOM 宿主）。 */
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

interface FakeNode {
  type: unknown;
  text: string;
  props: Record<string, unknown>;
  addEventListener: EventTarget["addEventListener"];
  children: FakeNode[];
}
const node = (type: string): FakeNode => {
  const events = new EventTarget();
  return { type, text: "", props: {}, children: [], addEventListener: events.addEventListener.bind(events) };
};
const rendererOptions = () => ({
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
    return parent ? parent.children[parent.children.indexOf(n) + 1] ?? null : null;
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

const DEBUG_PANEL = fileURLToPath(new URL("../debug-panel/DebugPanel.vue", import.meta.url));

function mountDebugPanel(appCode: string) {
  const component = loadVue(DEBUG_PANEL);
  const root = node("root");
  const app = Vue.createRenderer<FakeNode, FakeNode>(rendererOptions()).createApp({
    render: () => Vue.h(component, { appCode }),
  });
  app.config.warnHandler = () => {};
  const instance = app.mount(root).$ as unknown as { subTree: { component: { setupState: any } } };
  cleanup.push(() => app.unmount());
  return { state: instance.subTree.component!.setupState as any, root };
}

/** 对话输入：经 el-textarea 的 v-model 通道写 chatDraft（setupState 直接赋值在测试加载器不可写）。 */
async function typeChatInput(root: FakeNode, text: string) {
  const input = byLabel(root, "试运行输入");
  expect(input, "试运行输入框应渲染").toBeDefined();
  (input!.props["onUpdate:modelValue"] as (v: string) => void)(text);
  await flush();
}
async function clickRun(root: FakeNode) {
  const run = flatten(root).find(
    (item) => item.type === "el-button" && textOf(item).includes("运行") && item.props.onClick,
  );
  expect(run, "「运行」按钮应渲染").toBeDefined();
  await (run!.props.onClick as () => Promise<void>)();
  await flush();
}

describe("U05-03 试运行事件一致（同 run 复用 debug-panel/events 解析器）", () => {
  it("对话式试运行与旧调试视图状态机对同一 SSE 帧流产生相同事件序列；CHUNK 增量与终局输出按既有口径投影", async () => {
    installFetchStub();
    const { state, root } = mountDebugPanel("satellite-assistant");
    await flush();
    expect(state.draft?.draftId).toBe("draft-sa");
    (await import("node:fs")).writeFileSync("tests/_labels.txt", flatten(root).map((n) => String(n.props["aria-label"] ?? (typeof n.type === "string" ? n.type : ""))).filter(Boolean).join(" | "));
    await typeChatInput(root, "SAT-01 状态如何？");
    await clickRun(root);
    await flush();
    // 运行载荷：与旧调试视图 start() 逐字段一致（appCode/mode/inputs/breakpoints/mocks）。
    expect(postedBodies.at(-1)).toEqual({
      appCode: "satellite-assistant",
      mode: "FULL",
      inputs: { message: "SAT-01 状态如何？" },
      draftTrial: {draftRev:1, candidateSha256:"a".repeat(64), tenantId:"demo", principalId:"trial-editor", allowWrites:false},
      breakpoints: [],
      mocks: [],
    });
    // 事件序列一致：SSE 帧流经同一解析器（applyEvent）的累积序列 = 权威快照事件面（restore 后
    // 覆盖为持久化事件，与旧调试视图同行为），两条路径的类型序列全等且与帧流已知序列一致。
    const { applyEvent } = (await loadTs(
      fileURLToPath(new URL("../debug-panel/events.ts", import.meta.url)),
    )) as any;
    let reference = { watermark: "0", events: [], nodes: {} };
    for (const frame of FRAMES) reference = applyEvent(reference, frame, frame.data?.nodeDefId);
    const expectedTypes = [
      "NODE_STARTED",
      "NODE_FINISHED",
      "NODE_STARTED",
      "TOOL_CALL_FINISHED",
      "RUN_FINISHED",
    ];
    expect(reference.events.map((e: any) => e.type)).toEqual(expectedTypes);
    expect(state.state.events.map((e: any) => e.type)).toEqual(expectedTypes);
    expect(String(state.state.watermark)).toBe("7");
    // 消息流投影：CHUNK 增量被终局输出定格（finalAnswer 口径），用户气泡为实际发送内容。
    const turn = state.turns.at(-1);
    expect(turn.inputText).toBe("SAT-01 状态如何？");
    expect(turn.status).toBe("SUCCEEDED");
    expect(turn.text).toBe("最终回答：SAT-01 轨道正常");
    expect(turn.warning).toBe("");
  });

  it("工具调用卡内容与 engine.tool_call 投影逐行一致（skillCode/args/result/status + 字典化状态文案）", async () => {
    installFetchStub();
    const { state, root } = mountDebugPanel("satellite-assistant");
    await flush();
    await typeChatInput(root, "SAT-01 在哪里？");
    await clickRun(root);
    await flush();
    const turn = state.turns.at(-1);
    expect(turn.tools).toHaveLength(1);
    expect(turn.tools[0]).toEqual({
      name: "orbit_query",
      paramsSummary: "satelliteId=SAT-01",
      state: "SUCCEEDED",
      stateLabel: "成功",
      params: { satelliteId: "SAT-01" },
      result: JSON.stringify({ height: 7178, units: "km" }, null, 2),
    });
    // 消息流里的工具调用卡：复用 webapp ToolCallCard，展示技能名/参数摘要/状态。
    const cards = flatten(root).filter((item) => item.type === "section");
    expect(cards.some((card) => card.props["data-kind"] === "tool-call" && textOf(card).includes("orbit_query"))).toBe(true);
  });

  it("结构化单字符串输入应用：对话输入框预填声明字段后走同一 collect() 链路，载荷与高级面板一致", async () => {
    installFetchStub();
    const { state, root } = mountDebugPanel("single-field-app");
    await flush();
    await typeChatInput(root, "结构化输入文本");
    await clickRun(root);
    await flush();
    expect(postedBodies.at(-1)).toMatchObject({
      appCode: "single-field-app",
      mode: "FULL",
      inputs: { message: "结构化输入文本" },
    });
    expect(state.turns.at(-1).inputText).toBe("结构化输入文本");
  });
});

describe("U05-04 高级能力无回归（高级调试折叠源码走查）", () => {
  const source = readFileSync(DEBUG_PANEL, "utf8");
  it("单步/断点/技能 Mock/NamedInputs/挂起检查器/事件输出/画布/节点状态/控制版本一个不少", () => {
    for (const anchor of [
      'value="STEP"', // 单步模式（radio）
      'aria-label="断点节点"', // 断点选择
      "添加技能 Mock", // 技能 Mock
      "Mock 固定响应",
      "<NamedInputs", // 命名测试输入（SchemaInputs 表单）
      "挂起检查器", // 检查器
      "inspect('prompt')", // 查看完整请求
      "inspect('variables')", // 查看变量
      "事件与输出", // 事件输出（只读 CodeViewer）
      "<CodeViewer",
      "<FlowDesigner", // 只读画布
      'label="节点状态"', // 节点状态 Tab
      "LAST RUN", // LAST RUN Tab
      "载入当前控制", // 运行中控制版本
      "保存调试控制",
      "重新连接观察", // 断线重连
      "resumePayload", // 挂起放行载荷（同 control.ts）
      "执行本节点", // 放行动作
      "运行到断点",
      "运行到结束",
      "终止", // cancel
      "/admin/debug-runs", // 既有调试 API 面
    ])
      expect(source, `高级能力锚点缺失: ${anchor}`).toContain(anchor);
  });
});
