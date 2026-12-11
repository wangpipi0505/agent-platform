// U05-02：能力卡片墙契约一致——同选项下，卡片墙保存的 config 与改造前行编辑（改造前
// ChatConfig，fixture=HEAD 提交 855ec2ad..cdc6bff9 区间的行编辑实现）产出的 config 逐字段一致。
// 方法：新旧两个真实 SFC 挂同一伪 DOM 渲染器，stub 同一份目录 API，按同一组用户意图逐控件
// 驱动（绑技能+换模板+换模型+改内联提示词），保存时 emit 的载荷 toEqual 全等比较。
// 既有 planning-ui.check（配置页选本体保存）继续锁定本体链路；本组不重复。
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { compileScript, compileTemplate, parse } from "@vue/compiler-sfc";
import ts from "typescript";
import * as Vue from "vue";
import { afterEach, describe, expect, it } from "vitest";

const cleanup: (() => void)[] = [];
afterEach(() => cleanup.splice(0).forEach((close) => close()));

async function flush() {
  for (let index = 0; index < 14; index++) {
    await Promise.resolve();
    await Vue.nextTick();
  }
}

const fsPath = (url: URL) => fileURLToPath(url);

// —— 目录桩：新旧组件共享同一份选项数据（“同选项”口径的唯一天然来源）。 ——
const CATALOG = {
  models: [
    { id: 1, modelName: "deepseek-chat", displayName: "DeepSeek Chat", contextWindow: 65536, capabilities: ["chat", "tools"] },
    { id: 2, modelName: "deepseek-reasoner", displayName: "DeepSeek Reasoner", contextWindow: 32768, capabilities: ["chat", "json_mode"] },
  ],
  templates: [
    { code: "satellite-system", name: "卫星助手系统提示", status: "PUBLISHED", currentVersion: 2, variables: ["satelliteId", "windowHours"] },
    { code: "visibility-system", name: "可见性规划系统提示", status: "PUBLISHED", currentVersion: 1, variables: ["targetId", "stationCode"] },
  ],
  templateVersions: {
    "satellite-system": [{ version: 2, status: "PUBLISHED" }, { version: 1, status: "DEPRECATED" }],
    "visibility-system": [{ version: 1, status: "PUBLISHED" }],
  } as Record<string, { version: number; status: string }[]>,
  skills: [
    { code: "orbit_query", name: "轨道要素查询", description: "查询卫星当前轨道根数与星下点。", status: "PUBLISHED", currentVersion: 2, versions: [{ versionNo: 2, status: "PUBLISHED" }, { versionNo: 1, status: "PUBLISHED" }] },
    { code: "telemetry_fetch", name: "遥测片段提取", description: "按时间窗提取遥测参数片段。", status: "PUBLISHED", currentVersion: 1, versions: [{ versionNo: 1, status: "PUBLISHED" }] },
    { code: "payload_compat", name: "载荷兼容检查", description: "校验载荷频段与平台约束。", status: "DISABLED", currentVersion: 1 },
  ],
};
const catalogApi = async (url: string) => {
  const path = String(url);
  if (path === "/admin/model-entries") return CATALOG.models;
  if (path === "/admin/prompt-templates") return CATALOG.templates;
  if (path === "/admin/skills") return CATALOG.skills;
  if (path === "/admin/skills/semantic-catalog") return { releases: [] };
  const templateVersion = path.match(/^\/admin\/prompt-templates\/([^/]+)\/versions$/);
  if (templateVersion) return CATALOG.templateVersions[decodeURIComponent(templateVersion[1])] ?? [];
  const skill = path.match(/^\/admin\/skills\/([^/]+)$/);
  if (skill) return CATALOG.skills.find((s) => s.code === decodeURIComponent(skill[1])) ?? {};
  throw new Error("契约测试未登记的目录请求: " + path);
};
const stubAuth = {
  token: "demo",
  roles: ["ADMIN", "EDITOR"],
  can: () => true,
};

// —— SFC 加载器（schema-form.test.ts 同语义：compileScript + compileTemplate，
//    相对导入从所在目录解析；element-plus 以未解析元素渲染）。 ——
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

// 行编辑基线（fixture）与 admin/src 下同名邻接模块的映射：fixture 的 ./chat-config-schema、
// ./SkillReferencePicker、./OntologyPicker 指向仓库真实实现，保证“除卡片墙外完全同源”。
const fixtureDir = dirname(fsPath(new URL("./fixtures/chat-config-before-u05.vue", import.meta.url)));
const adminSrc = dirname(fsPath(new URL("../admin/src/ChatConfig.vue", import.meta.url)));
function rewriteFixtureModule(id: string, dir: string): string | undefined {
  if (dir !== fixtureDir) return undefined;
  const map: Record<string, string> = {
    "./chat-config-schema": "chat-config-schema.ts",
    "./chat-config-schema.ts": "chat-config-schema.ts",
    "./SkillReferencePicker.vue": "SkillReferencePicker.vue",
    "./OntologyPicker.vue": "OntologyPicker.vue",
  };
  const name = map[id];
  return name ? resolve(adminSrc, name) : undefined;
}

function loadRequire(id: string, dir: string): unknown {
  if (id === "vue") return Vue;
  if (id.includes("element-plus")) return { ElMessage: { success() {}, error() {} } };
  if (id.includes("/shared/api")) return { useApi: () => catalogApi, useAuth: () => stubAuth, createApi: () => catalogApi };
  if (id.startsWith(".")) {
    const rewritten = rewriteFixtureModule(id, dir);
    const finalTarget = rewritten ?? resolve(dir, id);
    if (finalTarget.endsWith(".vue")) return { default: loadVue(finalTarget) };
    if (readFileSyncSafe(finalTarget) && finalTarget.endsWith(".ts")) return loadTs(finalTarget);
    if (readFileSyncSafe(finalTarget + ".vue")) return { default: loadVue(finalTarget + ".vue") };
    if (readFileSyncSafe(finalTarget + ".ts")) return loadTs(finalTarget + ".ts");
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

// —— 伪 DOM 渲染（planning-ui/schema-form 同口径）。 ——
interface FakeNode {
  type: unknown;
  text: string;
  props: Record<string, unknown>;
  children: FakeNode[];
}
const node = (type: string): FakeNode => ({ type, text: "", props: {}, children: [] });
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
function byPlaceholder(root: FakeNode, placeholder: string): FakeNode | undefined {
  return flatten(root).find((item) => item.props["placeholder"] === placeholder);
}
function buttonByText(root: FakeNode, text: string): FakeNode | undefined {
  return flatten(root).find((item) => item.type === "el-button" && textOf(item).includes(text));
}

/** 挂目标组件；保存按钮点击 → 捕获 emit("save") 载荷。 */
function mountChatConfig(componentPath: string, config: Record<string, unknown>) {
  const component = loadVue(componentPath);
  const input = Vue.reactive({
    config: JSON.parse(JSON.stringify(config)),
    appCode: "satellite-assistant",
    bizCategory: "运行支持",
    onSave: undefined as ((value: unknown) => void) | undefined,
  }) as Record<string, unknown>;
  const saved: unknown[] = [];
  input["onSave"] = (value: unknown) => saved.push(value as Record<string, unknown>);
  const root = node("root");
  const app = Vue.createRenderer<FakeNode, FakeNode>(rendererOptions()).createApp({
    render: () => Vue.h(component, input),
  });
  app.config.warnHandler = () => {};
  app.mount(root);
  cleanup.push(() => app.unmount());
  return { root, saved };
}

const OLD_EDITOR = fsPath(new URL("./fixtures/chat-config-before-u05.vue", import.meta.url));
const NEW_EDITOR = fsPath(new URL("../admin/src/ChatConfig.vue", import.meta.url));

// 起始配置：含服务端管理字段（sha256）、模板主来源锁、透传键（temperature 等）——
// 卡片墙必须原样保留不认识/不呈现的字段（契约一致的核心风险面）。
const BASE_CONFIG = {
  modelBinding: { modelEntryId: 1 },
  promptSource: "TEMPLATE",
  promptRefs: [{ code: "satellite-system", version: 2, sha256: "sha256-prompt-satellite-system-v2" }],
  skillRefs: [{ code: "orbit_query", version: 1 }],
  guard: { roles: ["EDITOR"], attributes: { region: ["LOCAL"] } },
  requiredLabels: ["PUBLIC"],
  ontology: { space: "sp-observation", releaseId: "rel-observation-v1", version: "v1", contentDigest: "a".repeat(64) },
  temperature: 0.3,
  maxTurns: 12,
  knowledgeBases: ["kb-orbit-runbook"],
  welcome: "我是卫星运行助手",
  systemPrompt: "原始系统提示词",
};

/** 同一组用户意图，分别在新旧编辑器上执行：绑新技能(带精确版本)+换模板+换精确版本+换模型+改内联提示词。 */
async function driveSameActions(root: FakeNode, kind: "old" | "new") {
  // 1) 模型条目切换 1 → 2
  const model = kind === "old" ? byPlaceholder(root, "选择模型条目") : byLabel(root, "推理模型条目");
  expect(model, "模型选择控件应渲染").toBeDefined();
  (model!.props["onUpdate:modelValue"] as (v: unknown) => void)(2);
  await flush();
  // 2) 提示词模板切换 satellite-system → visibility-system（change 触发摘要清除）
  const template = kind === "old" ? byPlaceholder(root, "选择模板") : byLabel(root, "提示词模板");
  expect(template, "模板选择控件应渲染").toBeDefined();
  (template!.props["onUpdate:modelValue"] as (v: unknown) => void)("visibility-system");
  (template!.props.onChange as (v: unknown) => void)("visibility-system");
  await flush();
  // 3) 模板精确版本 2 → 1（行编辑=数字输入带 @change；卡片墙=精确版本下拉，update 即清摘要）
  const version = byLabel(root, "模板版本");
  expect(version, "模板版本控件应渲染").toBeDefined();
  (version!.props["onUpdate:modelValue"] as (v: unknown) => void)(1);
  const onVersionChange = version!.props.onChange as ((v: unknown) => void) | undefined;
  if (onVersionChange) onVersionChange(1);
  await flush();
  // 4) 绑定新技能 telemetry_fetch（精确版本 1）
  if (kind === "old") {
    const add = buttonByText(root, "添加技能");
    expect(add, "行编辑「添加技能」应渲染").toBeDefined();
    (add!.props.onClick as () => void)();
    await flush();
    const codeSelect = flatten(root)
      .filter((item) => item.type === "el-select" && item.props["placeholder"] === "选择技能")
      .at(-1);
    expect(codeSelect, "技能选择下拉应渲染").toBeDefined();
    (codeSelect!.props["onUpdate:modelValue"] as (v: unknown) => void)("telemetry_fetch");
    await flush();
    const versionSelect = flatten(root)
      .filter((item) => item.type === "el-select" && item.props["placeholder"] === "已发布版本")
      .at(-1);
    expect(versionSelect, "技能版本下拉应渲染").toBeDefined();
    (versionSelect!.props["onUpdate:modelValue"] as (v: unknown) => void)(1);
    await flush();
  } else {
    const card = flatten(root).find(
      (item) => (item.type === "button" || item.type === "div") && item.props["aria-label"] === "绑定技能 遥测片段提取",
    );
    expect(card, "技能卡墙卡片（点选即绑定）应渲染").toBeDefined();
    (card!.props.onClick as () => void)();
    await flush();
    const versionSelect = flatten(root)
      .filter((item) => item.props["aria-label"] === "技能版本")
      .at(-1);
    expect(versionSelect, "已绑定卡版本下拉应渲染").toBeDefined();
    (versionSelect!.props["onUpdate:modelValue"] as (v: unknown) => void)(1);
    await flush();
  }
  // 5) 内联提示词编辑
  const systemPrompt = byLabel(root, "系统提示词");
  expect(systemPrompt, "内联提示词控件应渲染").toBeDefined();
  (systemPrompt!.props["onUpdate:modelValue"] as (v: unknown) => void)("换模板后的系统提示词");
  await flush();
}

function payloadOf(saved: unknown[]): Record<string, unknown> {
  expect(saved.length, "保存应恰好触发一次").toBe(1);
  return JSON.parse(JSON.stringify(saved[0]));
}

describe("U05-02 契约一致（卡片墙 vs 行编辑，同选项逐字段对比）", () => {
  it("同选项编辑后保存：卡片墙载荷与行编辑载荷逐字段一致（含透传键与摘要清除）", async () => {
    const oldRun = mountChatConfig(OLD_EDITOR, BASE_CONFIG);
    await flush();
    const newRun = mountChatConfig(NEW_EDITOR, BASE_CONFIG);
    await flush();
    await driveSameActions(oldRun.root, "old");
    await driveSameActions(newRun.root, "new");
    const oldPayload = payloadOf((() => {
      const save = buttonByText(oldRun.root, "保存配置");
      (save!.props.onClick as () => void)();
      return oldRun.saved;
    })());
    const newPayload = payloadOf((() => {
      const save = buttonByText(newRun.root, "保存配置");
      (save!.props.onClick as () => void)();
      return newRun.saved;
    })());
    // 逐字段全等（快照对比口径）。
    expect(newPayload).toEqual(oldPayload);
    // 关键字段显式复核（防 toEqual 双方同错）。
    expect(newPayload.modelBinding).toEqual({ modelEntryId: 2 });
    expect(newPayload.promptRefs).toEqual([{ code: "visibility-system", version: 1 }]);
    expect(newPayload.skillRefs).toEqual([
      { code: "orbit_query", version: 1 },
      { code: "telemetry_fetch", version: 1 },
    ]);
    expect(newPayload.systemPrompt).toBe("换模板后的系统提示词");
    // 透传键与服务端管理字段两侧同样保留/清除：temperature 等未呈现键不丢；sha256 已清除。
    expect(newPayload.temperature).toBe(0.3);
    expect(newPayload.maxTurns).toBe(12);
    expect(newPayload.knowledgeBases).toEqual(["kb-orbit-runbook"]);
    expect(newPayload.welcome).toBe("我是卫星运行助手");
    expect(newPayload.ontology).toEqual(BASE_CONFIG.ontology);
    expect(newPayload.guard).toEqual(BASE_CONFIG.guard);
    expect(newPayload.requiredLabels).toEqual(["PUBLIC"]);
    expect(newPayload.promptSource).toBe("TEMPLATE");
  });

  it("空配置起步直接保存：卡片墙与行编辑产出的初始化脚手架逐字段一致", async () => {
    const oldRun = mountChatConfig(OLD_EDITOR, {});
    await flush();
    const newRun = mountChatConfig(NEW_EDITOR, {});
    await flush();
    for (const run of [oldRun, newRun]) {
      (buttonByText(run.root, "保存配置")!.props.onClick as () => void)();
    }
    expect(newRun.saved[0]).toEqual(JSON.parse(JSON.stringify(oldRun.saved[0])));
    expect(newRun.saved[0]).toMatchObject({
      modelBinding: {},
      promptRefs: [],
      skillRefs: [],
      guard: { roles: [], attributes: {} },
      requiredLabels: [],
    });
  });

  it("普通模式添加模板行：两侧新行同形（code+version），卡片墙版本下拉与行编辑数字输入同载荷", async () => {
    const config = { ...BASE_CONFIG, promptSource: undefined, systemPrompt: undefined } as Record<string, unknown>;
    delete (config as any).promptSource;
    const oldRun = mountChatConfig(OLD_EDITOR, config);
    await flush();
    const newRun = mountChatConfig(NEW_EDITOR, config);
    await flush();
    for (const run of [oldRun, newRun]) {
      const add = buttonByText(run.root, "添加模板");
      expect(add, "「添加模板」应渲染").toBeDefined();
      (add!.props.onClick as () => void)();
      await flush();
      const template =
        run === oldRun
          ? flatten(run.root).filter((item) => item.props["placeholder"] === "选择模板").at(-1)
          : flatten(run.root).filter((item) => item.props["aria-label"] === "提示词模板").at(-1);
      (template!.props["onUpdate:modelValue"] as (v: unknown) => void)("visibility-system");
      const onTemplateChange = template!.props.onChange as ((v: unknown) => void) | undefined;
      if (onTemplateChange) onTemplateChange("visibility-system");
      await flush();
      const versions = flatten(run.root).filter((item) => item.props["aria-label"] === "模板版本");
      const version = versions.at(-1)!;
      (version.props["onUpdate:modelValue"] as (v: unknown) => void)(1);
      const onVersionChange = version.props.onChange as ((v: unknown) => void) | undefined;
      if (onVersionChange) onVersionChange(1);
      await flush();
      (buttonByText(run.root, "保存配置")!.props.onClick as () => void)();
    }
    const oldPayload = JSON.parse(JSON.stringify(oldRun.saved[0]));
    const newPayload = JSON.parse(JSON.stringify(newRun.saved[0]));
    expect(newPayload).toEqual(oldPayload);
    expect((newPayload as any).promptRefs).toEqual([
      { code: "satellite-system", version: 2, sha256: "sha256-prompt-satellite-system-v2" },
      { code: "visibility-system", version: 1 },
    ]);
  });
});

// U05-01 配套走查（可执行形态）：卡片墙锚点齐全 + APPROVER 只读（按钮隐藏、数据照常渲染）。
// 工作区骨架（AppWorkspacePage 左锚点+分区）不在本卡改动面，由 workspace-shell.test.ts 锁定。
describe("U05 卡片墙锚点与只读矩阵（源码走查）", () => {
  const source = readFileSync(
    fileURLToPath(new URL("../admin/src/ChatConfig.vue", import.meta.url)),
    "utf8",
  );
  it("模型卡/提示词卡/技能卡墙/策略与安全四分区齐备，点选绑定+搜索+精确版本+查看契约+预览锚点齐全", () => {
    for (const anchor of [
      'aria-label="模型卡"', // 模型卡
      "capability-badges", // 能力徽标（上下文窗口/工具调用/结构化输出）
      "contextWindowLabel", // 上下文窗口徽标数据源
      'dictValue("model.capability"', // 能力枚举字典化（U16 规范）
      'aria-label="提示词卡"', // 提示词卡
      "templatePreviewHref", // 「预览」链接（跳 U10 模板详情锚）
      "草稿绑定版本", // 当前编辑引用与已发布上下文分别显示
      "templateVariables", // 变量列表
      'aria-label="技能卡墙"', // 技能卡墙
      "'绑定技能 '", // 点选即绑定卡片
      'aria-label="搜索技能"', // 按名称/职责搜索
      "查看契约", // 已绑卡片契约链接
      'skillContractHref', // 契约链接目标（技能详情页）
      "默认最新发布版", // 精确版本下拉默认提示
      "data-test=\"bound-skill-card\"", // 已绑定卡（移除按钮所在）
      'aria-label="策略与安全"', // 本体/角色/数据分类既有项收纳
      "使用完整配置编辑", // U07 SchemaForm 完整配置编辑保留
      "<SchemaForm",
      "保存配置", // 保存行为入口（载荷契约不变）
    ])
      expect(source, `卡片墙锚点缺失: ${anchor}`).toContain(anchor);
  });
  it("APPROVER 评审视图只读：写操作入口以 canEdit/v-permission 收口，展示数据不受角色影响", () => {
    // 点选绑定、移除、保存均在写权限内；版本下拉在只读下禁用；墙卡在只读渲染为非按钮。
    expect(source).toContain("function bindSkill(skill: any) {\n  if (!canEdit.value");
    expect(source).toContain(':is="canEdit ? \'button\' : \'div\'"');
    expect(source).toContain(':disabled="!canEdit"');
    expect(source).toContain('v-permission="\'edit\'"');
  });
});
