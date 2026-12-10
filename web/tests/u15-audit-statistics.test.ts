// U15（运行监控·审计·统计打磨）：三域页面与纯函数层回归锚。
// 判据覆盖：U15-01（趋势补零/告警计数卡状态）、U15-02（三条件组合查询+CSV 行数一致）、
// U15-03（五组卡视图模型：技能 TopN/模型用量/评测通过率/确认配对推导）、
// U15-04（统计页只读门：OPERATOR 可看、USER 拒绝）。
// 页面挂载沿用 frontend-query-state.test.ts 的 SFC setup 直跑模式（render=null，node 环境），
// 相对 TS 导入经本文件内小型 CJS 加载器求值（node 原生 require 不能读 TS）。
import { existsSync, readFileSync, statSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as Vue from 'vue';
import { describe, expect, it, vi } from 'vitest';
import {
  AUDIT_EXPORT_LIMIT,
  AUDIT_TIME_RANGES,
  buildAuditCsv,
  filterAuditRows,
  auditPrincipals,
  hasAuditFilter,
  withinTimeRange,
  type AuditRow,
} from '../admin/src/pages/audit-query';
import {
  confirmationStats,
  durationLabel,
  fillTrendBuckets,
  modelEntryLabel,
  modelTokenLabel,
  sourceAvailable,
  sourceReason,
} from '../admin/src/pages/statistics-portrait';

// 纯函数测试用固定"当前时间"；页面装配测试以真实 Date.now() 为基准（页面内过滤不注入时钟）。
const NOW = Date.parse('2026-12-09T12:00:00Z');
const at = (hoursBack: number) => new Date(NOW - hoursBack * 3_600_000).toISOString();
const liveH = (hoursBack: number) => new Date(Date.now() - hoursBack * 3_600_000).toISOString();

// ── SFC setup 直跑（与 frontend-query-state 同款宿主） ──────────────────────────
const chartStub = {
  init: () => ({ setOption() {}, resize() {}, dispose() {} }),
  chartBaseTheme: () => ({ tooltip: {}, legend: {} }),
};

function mount(name: string, api: any, props: any = {}) {
  const filename = new URL('../admin/src/' + name + '.vue', import.meta.url);
  // name 形如 'pages/AuditPage'（页面在 admin/src/pages/ 域下）。
  const { descriptor } = parse(readFileSync(filename, 'utf8'));
  const script = compileScript(descriptor, { id: name });
  const code = ts.transpileModule(script.content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const auth = Vue.reactive({ allowed: true, token: 'component-fixture-only', roles: ['ADMIN'], can() { return this.allowed && this.roles.includes('ADMIN'); } });
  const exports: any = {};
  const require = createRequire(import.meta.url);
  const moduleCache = new Map<string, { exports: any }>();
  function loadModule(path: string): any {
    if (moduleCache.has(path)) return moduleCache.get(path)!.exports;
    const out = ts.transpileModule(readFileSync(path, 'utf8'), { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
    const module_ = { exports: {} as any };
    moduleCache.set(path, module_);
    new Function('require', 'exports', out)((id: string) => shimRequire(id, path), module_.exports);
    return module_.exports;
  }
  function shimRequire(id: string, from: string): any {
    if (id === 'vue') return Vue;
    // 无路由上下文宿主：useResourceList 的 route 监听与 RouterLink 需要最小投影。
    if (id === 'vue-router')
      return { useRoute: () => ({ fullPath: '', params: {}, query: {} }), RouterLink: {} };
    if (id.endsWith('/api')) return { useApi: () => api, useAuth: () => auth };
    if (id.endsWith('/chart')) return chartStub;
    if (id.endsWith('/usePageOperation'))
      return {
        usePageTitle: () => {},
        // useResourceList 依赖的最小 operation 宿主（busy/error 落位，401/403 分支不入）。
        usePageOperation: () => {
          const busy = Vue.ref(false);
          const error = Vue.ref('');
          const trace = Vue.ref('');
          return {
            auth,
            api,
            busy,
            error,
            trace,
            current: () => true,
            success: () => {},
            failure: () => {},
            async operation(fn: () => Promise<void>) {
              busy.value = true;
              error.value = '';
              try {
                await fn();
              } catch (e: any) {
                error.value = e?.message || '请求失败，请稍后重试';
                trace.value = e?.traceId || '';
              } finally {
                busy.value = false;
              }
            },
          };
        },
      };
    if (id.endsWith('.vue')) return {};
    if (id.startsWith('./') || id.startsWith('../')) {
      const base = new URL('file:///' + from.replace(/\\/g, '/'));
      // TS 风格无扩展名导入：先试原路径，再补 .ts。
      for (const candidate of [fileURLToPath(new URL(id, base)), fileURLToPath(new URL(id + '.ts', base))]) {
        if (existsSync(candidate) && statSync(candidate).isFile())
          return /\.ts$/.test(candidate) ? loadModule(candidate) : require(candidate);
      }
      throw new Error(`Cannot resolve ${id} from ${from}`);
    }
    return require(id);
  }
  new Function('require', 'exports', code)((id: string) => shimRequire(id, fileURLToPath(filename)), exports);
  const component = exports.default;
  component.render = () => null;
  const renderer = Vue.createRenderer<any, any>({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null, createElement: () => ({}), createText: () => ({}), setText() {}, setElementText() {}, patchProp() {} });
  const input = Vue.reactive(props);
  const app = renderer.createApp({ render: () => Vue.h(component, input) });
  const instance = app.mount({}).$ as any;
  return { state: instance.subTree.component.setupState, auth, props: input, unmount: () => app.unmount() };
}
async function flush() { await Promise.resolve(); await Vue.nextTick(); await Promise.resolve(); await Vue.nextTick(); }

// ── 审计数据夹具（/admin/audit 投影行形状；固定 NOW 基准） ─────────────────────
const auditRows: AuditRow[] = [
  { runId: 'r_aaa', principalId: 'developer-v12', seq: 3, type: 'RUN_FINISHED', payload: '{"outcome":"SUCCEEDED"}', createdAt: at(1) },
  { runId: 'r_bbb', principalId: 'developer-v12', seq: 2, type: 'MODEL_DISPATCHED', payload: '{"entryId":7}', createdAt: at(3) },
  { runId: 'r_ccc', principalId: 'local-v12', seq: 1, type: 'RUN_STARTED', payload: '{"appCode":"demo"}', createdAt: at(30) },
  { runId: 'r_ddd', principalId: 'local-v12', seq: 5, type: 'INTEGRATION_PATH_FORBIDDEN', payload: '{"traceId":"t-9"}', createdAt: at(24 * 8) },
];

describe('U15 审计结构化查询（audit-query）', () => {
  it('时间范围快捷口径：1h/24h/7d 边界与不可解析时间', () => {
    expect(withinTimeRange(at(0.5), '1h', NOW)).toBe(true);
    expect(withinTimeRange(at(2), '1h', NOW)).toBe(false);
    expect(withinTimeRange(at(23), '24h', NOW)).toBe(true);
    expect(withinTimeRange(at(25), '24h', NOW)).toBe(false);
    expect(withinTimeRange(at(24 * 6), '7d', NOW)).toBe(true);
    expect(withinTimeRange(at(24 * 8), '7d', NOW)).toBe(false);
    expect(withinTimeRange('', '24h', NOW)).toBe(false);
    expect(withinTimeRange('not-a-time', '24h', NOW)).toBe(false);
    expect(withinTimeRange(undefined, '', NOW)).toBe(true);
  });

  it('U15-02 三条件组合查询：时间+主体+事件类型命中且行数一致', () => {
    // 24h + developer-v12 → r_aaa、r_bbb
    expect(filterAuditRows(auditRows, { range: '24h', principal: 'developer-v12', type: '', keyword: '' }, NOW).map((row) => row.runId)).toEqual(['r_aaa', 'r_bbb']);
    // 三条件叠加：7d + local-v12 + INTEGRATION_PATH_FORBIDDEN → 无命中（该行在 7d 外）
    expect(filterAuditRows(auditRows, { range: '7d', principal: 'local-v12', type: 'INTEGRATION_PATH_FORBIDDEN', keyword: '' }, NOW)).toEqual([]);
    // 关键词进 payload：traceId t-9 命中（时间不限）
    expect(filterAuditRows(auditRows, { range: '', principal: '', type: '', keyword: 't-9' }, NOW).map((row) => row.runId)).toEqual(['r_ddd']);
    expect(hasAuditFilter({ range: '', principal: '', type: '', keyword: '  ' })).toBe(false);
    expect(hasAuditFilter({ range: '1h', principal: '', type: '', keyword: '' })).toBe(true);
  });

  it('主体下拉选项=结果集去重排序', () => {
    expect(auditPrincipals(auditRows)).toEqual(['developer-v12', 'local-v12']);
    expect(auditPrincipals([{ principalId: '' }])).toEqual([]);
  });

  it('U15-02 导出 CSV：BOM+表头+行数与筛选一致+引号转义+字典中文事件列', () => {
    const csv = buildAuditCsv(auditRows, (value) => (value === 'RUN_FINISHED' ? '运行结束' : value ?? '—'));
    expect(csv.charCodeAt(0)).toBe(0xfeff);
    const lines = csv.slice(1).split('\r\n');
    expect(lines[0]).toBe('运行编码,事件,事件原码,操作者,序号,发生时间,上下文JSON');
    expect(lines.length).toBe(1 + auditRows.length);
    expect(lines[1]).toContain('运行结束');
    expect(lines[1]).toContain('RUN_FINISHED');
    // 含逗号与引号的 payload 必须被引号包裹且内部引号双写（RFC 4180）
    const quoted = buildAuditCsv([{ runId: 'r_x', payload: '{"a":"b,c"}' }], () => '事件');
    expect(quoted).toContain('"{""a"":""b,c""}"');
    expect(AUDIT_TIME_RANGES.map((option) => option.value)).toEqual(['', '1h', '24h', '7d']);
    expect(AUDIT_EXPORT_LIMIT).toBe(5000);
  });

  it('审计页装配：结构化筛选驱动过滤与 chips 状态（U15-02）', async () => {
    // 页面内过滤以真实 Date.now() 为基准，夹具时间随之生成。
    const pageRows: AuditRow[] = [
      { runId: 'r_aaa', principalId: 'developer-v12', seq: 3, type: 'RUN_FINISHED', payload: '{"outcome":"SUCCEEDED"}', createdAt: liveH(0.5) },
      { runId: 'r_bbb', principalId: 'developer-v12', seq: 2, type: 'MODEL_DISPATCHED', payload: '{"entryId":7}', createdAt: liveH(3) },
      { runId: 'r_ccc', principalId: 'local-v12', seq: 1, type: 'RUN_STARTED', payload: '{"appCode":"demo"}', createdAt: liveH(30) },
    ];
    const api = vi.fn(async (path: string) => (path.includes('/admin/audit') ? pageRows : []));
    const view = mount('pages/AuditPage', api);
    await flush();
    expect(view.state.filtered.length).toBe(3);
    view.state.auditFilter.range = '1h';
    view.state.auditFilter.principal = 'developer-v12';
    await flush();
    expect(view.state.filtered.length).toBe(1);
    expect(view.state.filtered[0].runId).toBe('r_aaa');
    expect(view.state.hasFilter).toBe(true);
    expect(view.state.chips.length).toBe(2);
    view.state.clearFilters();
    await flush();
    expect(view.state.hasFilter).toBe(false);
    expect(view.state.filtered.length).toBe(3);
    view.unmount();
  });
});

// ── 统计画像（statistics-portrait） ────────────────────────────────────────────
describe('U15 统计五组卡视图模型（statistics-portrait）', () => {
  it('趋势补零：缺桶计 0、总运行量守恒、缺成功率保持断点（U15-01/03）', () => {
    const points = [
      { bucket: '2026-12-09T10:00:00Z', total: 3, succeeded: 2, failed: 1, successRate: 0.5 },
      { bucket: '2026-12-09T08:00:00Z', total: 4, succeeded: 4, failed: 0, successRate: 1 },
    ];
    const filled = fillTrendBuckets(points, 'hour');
    expect(filled.labels).toEqual(['12-09 08:00', '12-09 09:00', '12-09 10:00']);
    expect(filled.volumes).toEqual([4, 0, 3]);
    expect(filled.totalRuns).toBe(7);
    expect(filled.rates).toEqual([1, null, 0.5]);
    const daily = fillTrendBuckets(
      [
        { bucket: '2026-12-07T00:00:00Z', total: 2, succeeded: 1, failed: 1, successRate: 0.5 },
        { bucket: '2026-12-09T00:00:00Z', total: 5, succeeded: 5, failed: 0, successRate: 1 },
      ],
      'day',
    );
    expect(daily.labels).toEqual(['12-07', '12-08', '12-09']);
    expect(daily.volumes).toEqual([2, 0, 5]);
    expect(fillTrendBuckets(undefined, 'hour').labels).toEqual([]);
  });

  it('模型用量标签：展示名回退与待计量口径（U15-03②）', () => {
    expect(modelEntryLabel({ modelEntryId: 7, displayName: 'GPT-4o', calls: 1 } as any)).toBe('GPT-4o');
    expect(modelEntryLabel({ modelEntryId: 7, displayName: null, calls: 1 } as any)).toBe('#7');
    expect(modelTokenLabel({ modelEntryId: 7, totalTokens: 1234, knownTokens: 1234, usageMissingCalls: 0 } as any)).toBe('1,234');
    expect(modelTokenLabel({ modelEntryId: 7, totalTokens: null, knownTokens: 100, usageMissingCalls: 2 } as any)).toBe('100（待计量 2 次）');
  });

  it('来源级容错：unavailable 如实降级不冒充空数据', () => {
    expect(sourceAvailable({ available: true })).toBe(true);
    expect(sourceAvailable({ available: false, reason: '连接失败' })).toBe(false);
    expect(sourceAvailable(undefined)).toBe(true);
    expect(sourceReason({ available: false, reason: '连接失败' })).toBe('连接失败');
    expect(sourceReason({ available: false })).toBe('统计来源暂不可用');
    expect(sourceReason(null)).toBe('统计来源暂不可用');
  });

  it('U15-03⑤ 确认时效：RECORDED→DONE 配对均值；其余类型如实不可推导', () => {
    const rows = [
      { runId: 'r_1', type: 'APPROVAL_RECORDED', payload: '{"nodeInstanceId":"n1"}', createdAt: '2026-12-09T10:00:00Z' },
      { runId: 'r_1', type: 'APPROVAL_DONE', payload: '{"nodeInstanceId":"n1"}', createdAt: '2026-12-09T10:30:00Z' },
      { runId: 'r_2', type: 'APPROVAL_RECORDED', payload: '{"nodeInstanceId":"n2"}', createdAt: '2026-12-09T11:00:00Z' },
      { runId: 'r_2', type: 'APPROVAL_DONE', payload: '{"nodeInstanceId":"n2"}', createdAt: '2026-12-09T12:00:00Z' },
      // 有 DONE 无 RECORDED（窗口外受理）：不计入均值
      { runId: 'r_3', type: 'APPROVAL_DONE', payload: '{"nodeInstanceId":"n3"}', createdAt: '2026-12-09T12:30:00Z' },
    ];
    const stats = confirmationStats({ publishReview: 2, highRisk: 1, planConfirmation: 0, draftMemory: 3 }, rows, NOW);
    expect(stats.map((row) => row.label)).toEqual(['发布评审', '高风险确认', '计划确认', '草稿记忆']);
    const highRisk = stats.find((row) => row.key === 'highRisk')!;
    expect(highRisk.pending).toBe(1);
    expect(highRisk.paired).toBe(2);
    expect(highRisk.averageMinutes).toBe(45);
    const publish = stats.find((row) => row.key === 'publishReview')!;
    expect(publish.pending).toBe(2);
    expect(publish.paired).toBeNull();
    expect(publish.averageMinutes).toBeNull();
    // counts 不可达（OPERATOR）：pending=null，不伪造
    const noCounts = confirmationStats(null, rows, NOW);
    expect(noCounts.every((row) => row.pending === null)).toBe(true);
    expect(durationLabel(45)).toBe('45 分钟');
    expect(durationLabel(90)).toBe('1.5 小时');
    expect(durationLabel(null)).toBe('—');
  });

  it('U15-03 统计页装配：五组卡视图模型与只读门（U15-04）', async () => {
    const portrait = {
      days: 7,
      evaluations: { available: true, daily: [{ date: '2026-12-08T00:00:00Z', reports: 1, cases: 4, passed: 3, passRate: 0.75 }] },
      skills: { available: true, top: [{ skillCode: 'gsa-text', calls: 9, succeeded: 8, failed: 1, successRate: 0.8889 }] },
      models: { available: false, reason: '连接失败' },
    };
    const trend = { hours: 24, days: 7, hourly: [], daily: [{ bucket: '2026-12-08T00:00:00Z', total: 6, succeeded: 4, failed: 2, successRate: 0.6667 }] };
    const audit = [
      { runId: 'r_1', type: 'APPROVAL_RECORDED', payload: '{"nodeInstanceId":"n1"}', createdAt: '2026-12-09T10:00:00Z' },
      { runId: 'r_1', type: 'APPROVAL_DONE', payload: '{"nodeInstanceId":"n1"}', createdAt: '2026-12-09T10:30:00Z' },
    ];
    const api = vi.fn(async (path: string) => {
      if (path.includes('/admin/statistics/portrait')) return portrait;
      if (path.includes('/admin/operations/trend')) return trend;
      if (path.includes('/admin/confirmation-center/counts')) throw new Error('当前账号没有此操作权限');
      if (path.includes('/admin/audit')) return audit;
      throw new Error('unexpected ' + path);
    });
    const view = mount('pages/StatisticsPage', api);
    await flush();
    expect(view.state.canView).toBe(true);
    expect(view.state.runTrend.totalRuns).toBe(6);
    expect(view.state.evaluationTrend.volumes).toEqual([4]);
    expect(view.state.evaluationTrend.rates).toEqual([0.75]);
    expect(view.state.skillTop[0].skillCode).toBe('gsa-text');
    expect(view.state.modelRows).toEqual([]);
    expect(sourceAvailable(view.state.portrait.models)).toBe(false);
    expect(view.state.confirmCountsAvailable).toBe(false);
    const highRisk = view.state.confirmRows.find((row: any) => row.key === 'highRisk');
    expect(highRisk.paired).toBe(1);
    expect(highRisk.averageMinutes).toBe(30);
    // U15-04：无 ADMIN/OPERATOR 角色 → 只读门拒绝
    view.unmount();
    const denied = mount('pages/StatisticsPage', api);
    denied.auth.roles = ['USER'];
    await flush();
    expect(denied.state.canView).toBe(false);
    denied.unmount();
  });

  it('U15-01 运行中心装配：24h 趋势补零与待处理告警计数卡（告警表能力不回退）', async () => {
    const overview = { checkedAt: '2026-12-09T12:00:00Z', windowMinutes: 1440, openAlerts: 2, runs: {}, checks: [{ key: 'engine', label: '运行时', ok: true, latencyMs: 12, detail: '运行正常' }], retention: {} };
    const alerts = [
      { id: 'a1', status: 'OPEN', severity: 'CRITICAL', title: '失败率超阈值', lastSeenAt: at(1) },
      { id: 'a2', status: 'ACK', severity: 'WARNING', title: '健康检查拒绝', lastSeenAt: at(2) },
    ];
    const trend = { hours: 24, days: 1, hourly: [{ bucket: '2026-12-09T11:00:00Z', total: 2, succeeded: 1, failed: 1, successRate: 0.5 }], daily: [] };
    const api = vi.fn(async (path: string) => {
      if (path.includes('/admin/operations/overview')) return overview;
      if (path.includes('/admin/operations/alerts/evaluate')) return alerts;
      if (path.includes('/admin/operations/alerts')) return alerts;
      if (path.includes('/admin/operations/trend')) return trend;
      throw new Error('unexpected ' + path);
    });
    const view = mount('pages/OperationsPage', api);
    await flush();
    expect(view.state.openAlerts).toBe(2);
    expect(view.state.openAlertCount).toBe(1);
    expect(view.state.hourlyTrend.labels).toEqual(['12-09 11:00']);
    expect(view.state.hourlyTrend.volumes).toEqual([2]);
    expect(view.state.trendFailed).toBe(false);
    view.unmount();
  });
});
