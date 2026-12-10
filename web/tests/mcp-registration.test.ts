import { existsSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as Vue from 'vue';
import { describe, expect, it, vi } from 'vitest';
import * as templateForm from '../admin/src/pages/resources/prompt-template-form';

// SFC 的相对导入本应相对组件文件（admin/src）解析，但这里把组件转成 CommonJS 后从 tests/
// 调 require，相对路径会错位到 agent-platform/shared。shared 模块单独按 web/shared 解析并转译；
// shared 模块自身的相对依赖（artifact-upload→./mock-artifacts、useUnsavedChanges→./components/DangerConfirm）
// 也按同一规则递归解析，import.meta.env 引用（mock-artifacts）以空 env 桩替换（测试环境非 mock 模式），
// 保持真实模块语义而非浅桩。
const sharedCache = new Map<string, Record<string, unknown>>();
function sharedModule(id: string, fallback: NodeRequire): Record<string, unknown> {
  const name = id.slice(id.lastIndexOf('/shared/') + '/shared/'.length).replace(/\.ts$/, '');
  const cached = sharedCache.get(name);
  if (cached) return cached;
  const source = readFileSync(new URL(`../shared/${name}.ts`, import.meta.url), 'utf8');
  const code = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText.replace(/\bimport\.meta\b/g, 'importMetaShim');
  const loaded: { exports: Record<string, unknown> } = { exports: {} };
  sharedCache.set(name, loaded.exports);
  new Function('require', 'exports', 'importMetaShim', code)((nested: string) => nested.startsWith('./') ? sharedModule('/shared/' + nested.slice(2), fallback) : fallback(nested), loaded.exports, { env: {} });
  return loaded.exports;
}

// Real SFC setup/watchers; the browser fixture separately exercises rendered controls.
function mount(name: string, props: any, api: any = vi.fn(async (..._args: any[]) => ({}))) {
  const { descriptor, errors } = parse(readFileSync(new URL('../admin/src/' + name + '.vue', import.meta.url), 'utf8'));
  expect(errors).toEqual([]);
  const code = ts.transpileModule(compileScript(descriptor, { id: name }).content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const auth = Vue.reactive({ token: 'fixture-one', roles: ['EDITOR', 'ADMIN'], user: { tenantId: 'tenant-one', principalId: 'owner' }, edit: true, admin: true, can(permission: string) { return !!this.token && (permission === 'admin' ? this.admin : this.edit); } });
  const exports: any = {}, require = createRequire(import.meta.url);
  new Function('require', 'exports', code)((id: string) => id === 'vue' ? Vue : id.endsWith('/api') ? { useApi: () => api, useAuth: () => auth } : id.endsWith('.vue') ? {} : id.endsWith('/controlled-test') ? { completedControlledCall: () => false } : id.endsWith('/service-access') ? { serviceAccess: () => null, probeView: () => ({ label: '尚未探测', type: 'info', detail: '' }) } : id.endsWith('/prompt-template-form') ? templateForm : id.includes('/shared/') ? sharedModule(id, require) : require(id), exports);
  exports.default.render = () => null;
  const renderer = Vue.createRenderer<any, any>({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null, createElement: () => ({}), createText: () => ({}), setText() {}, setElementText() {}, patchProp() {} });
  const input = Vue.reactive(props), app = renderer.createApp({ render: () => Vue.h(exports.default, input) });
  const instance = app.mount({}).$ as any;
  return { state: instance.subTree.component.setupState, auth, props: input, api, unmount: () => app.unmount() };
}
function deferred() { let resolve!: (v: any) => void, reject!: (e: any) => void; const promise = new Promise((yes, no) => { resolve = yes; reject = no; }); return { promise, resolve, reject }; }
async function flush() { await Promise.resolve(); await Vue.nextTick(); await Promise.resolve(); await Vue.nextTick(); }
const initial = (type = 'MCP') => ({ code: 'lookup', name: '查询', type, endpoint: 'https://fixture.invalid/sse', toolName: '', authRef: '', inputSchema: { type: 'object' }, outputSchema: { type: 'object' }, execution: { readonly: true }, guard: { roles: ['EDITOR', 'analyst'], attributes: { domain: ['test'] } } });
const definition = (extra: any = {}) => ({ ...initial(), toolName: 'lookup_exact.v2', status: 'DRAFT', ...extra });
const discovered = { protocolVersion: '2024-11-05', serverInfo: { name: 'fixture', version: '1' }, capabilities: { tools: {} }, tools: [{ name: 'lookup_exact.v2', description: '远端说明', inputSchema: { type: 'object', additionalProperties: false, properties: { query: { type: 'string', minLength: 2 } }, required: ['query'] } }], limits: { tools: 100, pages: 16 } };
const panelExists = () => existsSync(new URL('../admin/src/McpToolsPanel.vue', import.meta.url));

describe('MCP registration wizard', () => {
  it('blocks a blank or whitespace tool binding at the connection step', async () => {
    const v = mount('SkillWizard', { initial: initial(), onSave: () => {} }); await flush();
    v.state.step = 1; await v.state.next(); expect(v.state.step).toBe(1); expect(String(v.state.error)).toContain('工具名');
    v.state.value.toolName = '   '; await v.state.next(); expect(v.state.step).toBe(1); v.unmount();
  });
  it('keeps the exact tool binding and existing guard when registering', async () => {
    const saved: any[] = [];
    const v = mount('SkillWizard', { initial: { ...initial(), toolName: 'lookup_exact.v2' }, onSave: (value: any) => saved.push(value) });
    await flush();
    for (let i = 0; i < 5; i++) await v.state.next();
    expect(v.state.step).toBe(5); expect(v.state.value.toolName).toBe('lookup_exact.v2');
    await v.state.submit();
    expect(saved[0].toolName).toBe('lookup_exact.v2'); expect(saved[0].guard).toEqual(initial().guard); v.unmount();
  });
  it.each(['HTTP', 'ALGORITHM'])('does not require MCP fields for %s', async type => {
    const v = mount('SkillWizard', { initial: initial(type), onSave: () => {} }); await flush();
    v.state.step = 1; await v.state.next(); expect(v.state.step).toBe(2); expect(v.state.error).toBe(''); v.unmount();
  });
});

describe('selected skill definition', () => {
  it('uses the selected nested definition, never the published top-level binding', async () => {
    const api = vi.fn(async (path: string) => path === '/admin/model-entries' ? [] : { ...definition({ type: 'HTTP', toolName: 'published_wrong', currentVersion: 1 }), versions: [{ versionNo: 2, status: 'DRAFT', type: 'HTTP', toolName: 'flat_wrong', definition: definition({ toolName: 'draft_exact', authRef: 'secret_ref' }) }, { versionNo: 1, status: 'PUBLISHED', definition: definition({ type: 'HTTP', toolName: 'published_wrong' }) }] });
    const v = mount('ResourceDetail', { resource: { code: 'lookup' }, kind: 'skill' }, api); await flush();
    expect(v.state.selectedDefinition?.toolName).toBe('draft_exact'); expect(v.state.selectedDefinition?.type).toBe('MCP'); expect(v.state.selectedDefinition?.status).toBe('DRAFT'); expect(v.state.connectionSchema).toEqual(initial().inputSchema);
    v.state.selected = 1; await flush(); expect(v.state.selectedDefinition?.type).toBe('HTTP'); expect(v.state.selectedDefinition?.status).toBe('PUBLISHED'); v.unmount();
  });
  it('discards stale resource loads after switching code or account', async () => {
    const gate = deferred(); const api = vi.fn((path: string) => path === '/admin/model-entries' ? Promise.resolve([]) : path.endsWith('/lookup') ? gate.promise : Promise.resolve({ versions: [{ versionNo: 8, status: 'DRAFT', definition: definition({ toolName: 'new_exact' }) }] }));
    const v = mount('ResourceDetail', { resource: { code: 'lookup' }, kind: 'skill' }, api); v.props.resource = { code: 'second' }; await flush(); gate.resolve({ versions: [{ versionNo: 2, status: 'DRAFT', definition: definition({ toolName: 'stale' }) }] }); await flush();
    expect(v.state.selectedDefinition?.toolName).toBe('new_exact'); v.auth.user = { tenantId: 'other', principalId: 'other' }; await flush(); expect(v.state.selectedDefinition?.toolName).not.toBe('stale'); v.unmount();
  });
});

describe('explicit MCP tools discovery', () => {
  it('provides the real isolated MCP panel', () => { expect(panelExists()).toBe(true); });
  it('only POSTs the saved selected draft without body, then preserves raw schema and exact name matching', async () => {
    if (!panelExists()) return;
    const v = mount('McpToolsPanel', { code: 'lookup/two', version: 2, definition: definition() }, vi.fn(async () => structuredClone(discovered)));
    await flush(); expect(v.api).not.toHaveBeenCalled(); await v.state.check();
    expect(v.api).toHaveBeenCalledExactlyOnceWith('/admin/skills/lookup%2Ftwo/drafts/2/mcp-tools', 'POST', undefined, expect.any(AbortSignal));
    expect(v.state.discovery.tools[0].inputSchema).toEqual(discovered.tools[0].inputSchema); expect(v.state.boundExists).toBe(true); v.unmount();
  });
  it.each([{ type: 'HTTP' }, { status: 'PUBLISHED' }, { status: 'ARCHIVED' }])('rejects an ineligible selected version %j', async change => {
    if (!panelExists()) return; const v = mount('McpToolsPanel', { code: 'lookup', version: 2, definition: definition(change) }); await v.state.check(); expect(v.api).not.toHaveBeenCalled(); v.unmount();
  });
  it('requires EDITOR and ADMIN for credential-backed discovery with a useful reason', async () => {
    if (!panelExists()) return; const v = mount('McpToolsPanel', { code: 'lookup', version: 2, definition: definition() }); v.auth.edit = false; await v.state.check(); expect(v.api).not.toHaveBeenCalled(); expect(v.state.blockReason).toContain('EDITOR');
    v.auth.edit = true; v.auth.admin = false; v.props.definition = definition({ authRef: ' secret_ref ' }); await flush(); await v.state.check(); expect(v.api).not.toHaveBeenCalled(); expect(v.state.blockReason).toContain('ADMIN'); v.unmount();
  });
  it('uses the selected public authConfigured flag when the reference is redacted', async () => {
    const v = mount('McpToolsPanel', { code: 'lookup', version: 2, definition: definition({ authRef: undefined, authConfigured: true }) });
    v.auth.admin = false; await flush(); await v.state.check(); expect(v.api).not.toHaveBeenCalled(); expect(v.state.blockReason).toContain('ADMIN'); v.unmount();
  });
  it.each(['version', 'code', 'token', 'principal', 'tenant', 'permission', 'roles', 'definition', 'unmount'])('aborts and ignores late results after %s changes', async change => {
    if (!panelExists()) return; const gate = deferred(); const v = mount('McpToolsPanel', { code: 'lookup', version: 2, definition: definition() }, vi.fn(() => gate.promise)); const pending = v.state.check(); expect(v.api).toHaveBeenCalledTimes(1); const signal = (v.api.mock.calls[0] as any)[3];
    if (change === 'version') v.props.version = 3; if (change === 'code') v.props.code = 'other'; if (change === 'token') v.auth.token = 'two'; if (change === 'principal') v.auth.user.principalId = 'other'; if (change === 'tenant') v.auth.user.tenantId = 'other'; if (change === 'permission') v.auth.edit = false; if (change === 'roles') v.auth.roles = ['EDITOR', 'ADMIN', 'analyst']; if (change === 'definition') v.props.definition = definition({ toolName: 'different' }); if (change === 'unmount') v.unmount();
    await flush(); expect(signal.aborted).toBe(true); gate.resolve(discovered); await pending; expect(v.state.discovery).toBeUndefined(); expect(v.state.checking).toBe(false); if (change !== 'unmount') v.unmount();
  });
  it('prevents duplicate requests and stale finally from unlocking a newer check', async () => {
    if (!panelExists()) return; const one = deferred(), two = deferred(); const v = mount('McpToolsPanel', { code: 'lookup', version: 2, definition: definition() }, vi.fn().mockImplementationOnce(() => one.promise).mockImplementationOnce(() => two.promise));
    const old = v.state.check(); await v.state.check(); expect(v.api).toHaveBeenCalledTimes(1); v.props.version = 3; await flush(); const next = v.state.check(); one.resolve(discovered); await old; expect(v.state.checking).toBe(true); expect(v.state.discovery).toBeUndefined(); two.resolve(discovered); await next; expect(v.state.checking).toBe(false); v.unmount();
  });
  it('shows a missing exact binding and permits an explicit retry after a failed request', async () => {
    if (!panelExists()) return; const v = mount('McpToolsPanel', { code: 'lookup', version: 2, definition: definition({ toolName: 'LOOKUP_EXACT.v2' }) }, vi.fn().mockRejectedValueOnce(Error('服务暂时不可用')).mockResolvedValueOnce(discovered));
    await v.state.check(); expect(v.state.error).toContain('服务暂时不可用'); expect(v.state.checking).toBe(false); expect(v.api).toHaveBeenCalledTimes(1); await v.state.check(); expect(v.state.error).toBe(''); expect(v.state.boundExists).toBe(false); expect(v.api).toHaveBeenCalledTimes(2); v.unmount();
  });
  it('discards old errors and rejects malformed discovery without fallback data', async () => {
    if (!panelExists()) return; const gate = deferred(); const v = mount('McpToolsPanel', { code: 'lookup', version: 2, definition: definition() }, vi.fn().mockImplementationOnce(() => gate.promise).mockResolvedValueOnce({ tools: [{ name: 'bad' }] }));
    const pending = v.state.check(); expect(v.api).toHaveBeenCalledTimes(1); v.props.version = 3; await flush(); gate.reject(Error('stale error')); await pending; expect(v.state.error).toBe(''); await v.state.check(); expect(v.state.discovery).toBeUndefined(); expect(v.state.error).not.toBe(''); v.unmount();
  });
});

describe('skill guard role matching', () => {
  it('previews and saves any, restores drafts, and defaults old drafts to all', async () => {
    const saved: any[] = [];
    const v = mount('SkillWizard', { initial: definition(), onSave: (value: any) => saved.push(value) });
    await flush();
    const summary = () => v.state.reviewGroups.find((group: any) => group.title === '权限守卫').data;
    expect(summary().rolesMode).toBe('all');
    const draft = definition({ guard: { ...initial().guard, rolesMode: 'any' } });
    v.state.applyDraft({ value: draft, step: 4 });
    expect(summary().rolesMode).toBe('any');
    v.state.roles = 'BUILDER, OPERATOR';
    await flush();
    const expected = { ...initial().guard, roles: ['BUILDER', 'OPERATOR'], rolesMode: 'any' };
    expect(v.state.value.guard).toEqual(expected);
    await v.state.submit();
    expect(saved[0].guard).toEqual(expected);
    v.unmount();
  });
});
