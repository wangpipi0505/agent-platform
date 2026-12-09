// R10（SCN-004）+U07：通用PROCESS登记页面——类型选项/按类型清理不相容字段/process子契约
// 表单化（SchemaForm「Schema 编辑模式」，源码模式兜底）；契约校验以服务端
// ProcessContract.parse 为准（ProcessContractTest），本测试锁定提交形状与入口行为。
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as Vue from 'vue';
import { afterEach, expect, it, vi } from 'vitest';

const cleanup: (() => void)[] = [];
afterEach(() => { cleanup.splice(0).forEach(close => close()); vi.unstubAllGlobals(); });
async function flush() {
  for (let index = 0; index < 12; index++) { await Promise.resolve(); await Vue.nextTick(); }
}

function initial(type: string) {
  return {
    code: 'process_demo', name: '本地算法', type, description: '受控进程',
    endpoint: 'https://old.example.test', authRef: 'vault:legacy', toolName: 'stale',
    inputSchema: { type: 'object' }, outputSchema: { type: 'object' },
    execution: { readonly: true, sideEffect: false, idempotent: true, cancellable: false },
    guard: { roles: [], attributes: {} }, timeoutMs: 30000,
  };
}

/** 与现有页面测试相同：真实SFC setup/生命周期，只替换子组件与共享模块。 */
function mountWizard(type: string) {
  const saved: any[] = [];
  const { descriptor, errors } = parse(readFileSync(new URL('../admin/src/SkillWizard.vue', import.meta.url), 'utf8'));
  expect(errors).toEqual([]);
  const code = ts.transpileModule(compileScript(descriptor, { id: 'SkillWizardProcess' }).content,
    { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const exports = {} as { default: Vue.Component & { render: () => null } }, require = createRequire(import.meta.url);
  new Function('require', 'exports', code)((id: string) => id === 'vue' ? Vue
    : id.endsWith('.vue') ? { default: { render: () => null } }
    : require(id), exports);
  exports.default.render = () => null;
  const renderer = Vue.createRenderer<object, object>({
    createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null,
    createElement: () => ({}), createText: () => ({}), setText() {}, setElementText() {}, patchProp() {},
  });
  const app = renderer.createApp({
    render: () => Vue.h(exports.default, {
      initial: initial(type),
      onSave: (value: any) => saved.push(value),
      onOpenImported: () => {},
    }),
  });
  const instance = app.mount({}).$ as unknown as { subTree: { component: { setupState: any } } };
  cleanup.push(() => app.unmount());
  return { state: instance.subTree.component!.setupState as any, saved };
}

const validProcess = {
  command: ['C:/apps/worker/algorithm-worker.jar'],
  workDirRoot: 'C:/apps/worker/runs',
  timeoutMs: 120000,
};

it('切换到PROCESS清除endpoint/httpMapping/toolName/authRef并补process空对象，切回HTTP清除process', async () => {
  const page = mountWizard('HTTP');
  await flush();
  page.state.value.type = 'PROCESS';
  await flush();
  expect(page.state.value.endpoint).toBeUndefined();
  expect(page.state.value.toolName).toBeUndefined();
  expect(page.state.value.authRef).toBeUndefined();
  // U07：process 子契约由 SchemaForm 表单化承载，根对象先行兜底（载荷语义不变）。
  expect(page.state.value.process).toEqual({});
  page.state.value.process = validProcess;
  page.state.value.type = 'HTTP';
  await flush();
  expect(page.state.value.process).toBeUndefined();
});

it('PROCESS在连接步骤接受合法process对象并走完全流程，最终负载不含endpoint/httpMapping', async () => {
  const page = mountWizard('HTTP');
  await flush();
  page.state.value.type = 'PROCESS';
  await flush();
  // 走到连接步骤（步骤0必填已由initial满足）。
  await page.state.next();
  expect(page.state.step).toBe(1);
  page.state.value.process = validProcess;
  await page.state.next();
  expect(page.state.step).toBe(2);
  await page.state.next(); // 执行属性
  await page.state.next(); // 权限守卫
  await page.state.next(); // 检查注册（末步=分组只读摘要）
  expect(page.state.step).toBe(5);
  expect(page.state.value.process).toEqual(validProcess);
  expect(page.state.value.endpoint).toBeUndefined();
  expect(page.state.value.httpMapping).toBeUndefined();
  expect(page.state.value.authRef).toBeUndefined();
  expect(page.state.value.toolName).toBeUndefined();
  await page.state.submit();
  expect(page.saved).toHaveLength(1);
  expect(page.saved[0].type).toBe('PROCESS');
  expect(page.saved[0].process).toEqual(validProcess);
  expect(page.saved[0].guard).toEqual({ roles: [], attributes: {} });
});

it('HTTP原入口有效：endpoint缺失仍在连接步骤拒绝且不前进（字段级校验文案）', async () => {
  const page = mountWizard('HTTP');
  await flush();
  page.state.value.endpoint = '';
  await page.state.next(); // 先到连接步骤
  await page.state.next(); // 从连接步骤前进触发endpoint校验
  expect(page.state.step).toBe(1);
  expect(String(page.state.error)).toContain('http/https');
});

it('六步向导与末步分组只读摘要（不再裸 pre）', async () => {
  const page = mountWizard('HTTP');
  await flush();
  expect(page.state.wizardSteps).toHaveLength(6);
  expect(page.state.wizardSteps.map((s: any) => s.title)).toEqual(['基本信息', '接口连接', '输入输出', '执行属性', '权限守卫', '检查注册']);
  for (let i = 0; i < 5; i++) await page.state.next();
  expect(page.state.step).toBe(5);
  // 末步检查注册：分组只读摘要（CodeViewer），包含基本信息/接口连接等分组标题。
  const groups = page.state.reviewGroups.map((group: any) => group.title);
  expect(groups).toContain('基本信息');
  expect(groups).toContain('接口连接');
  expect(groups).toContain('输入 JSON Schema');
  expect(groups).toContain('权限守卫');
});

it('submit 失败回跳对应步（既有口径保留）', async () => {
  const page = mountWizard('HTTP');
  await flush();
  page.state.value.name = '';
  await page.state.next(); // 停在步骤0（name 必填）
  expect(page.state.step).toBe(0);
  expect(String(page.state.error)).toContain('名称');
  page.state.value.name = '恢复后的名称';
  await page.state.next();
  expect(page.state.step).toBe(1);
  page.state.value.endpoint = '';
  await page.state.submit();
  // 全步复检：回跳到连接步骤。
  expect(page.state.step).toBe(1);
  expect(page.saved).toHaveLength(0);
});
