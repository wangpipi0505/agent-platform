<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { init } from "../../shared/chart";
import { chartBaseTheme } from "../../shared/chart";
import { evaluationSummary, evaluationLabel, pendingCase, evaluationEvidenceLabel } from './evaluation-observer';
import { dict, dictValue } from '../../shared/dict';
import { reasonCodeText } from '../../shared/reason-code-text';
import { describeAssertion } from '../../shared/assertion';
import CodeViewer from '../../shared/CodeViewer.vue';
const props = defineProps<{ report: any; binding?: any }>();
const stats = computed(() => evaluationSummary(props.report));

// U16：用例结果/报告状态/归因全部经 shared/dict（全站唯一映射点），组件内不再散落 labels 三元翻译。
function result(row: any) {
  return pendingCase(row.status)
    ? dictValue('report.status', row.status)
    : row.status === 'SUCCEEDED'
      ? (row.passed ? dict('report.result.PASS') : dict('report.result.OUTPUT_MISMATCH'))
      : row.error ? dict('report.result.ERROR') : dictValue('report.status', row.status);
}
/** 用例是否已通过（与统计口径 evaluationSummary.passed 一致）。 */
function isPassed(row: any) {
  return row.status === 'SUCCEEDED' && row.passed === true;
}
/** 结果原因码：结构化 error.reasonCode / 顶层 reasonCode，已知码给中文兜底文案。 */
function reasonOf(row: any): string {
  const code =
    (typeof row.reasonCode === 'string' && row.reasonCode) ||
    (typeof row.error?.reasonCode === 'string' && row.error.reasonCode) ||
    '';
  if (!code) return '';
  return reasonCodeText(code) ?? code;
}
function pct(value: number) { return `${Math.round(value * 1000) / 10}%`; }

// ── U11（卡面 §2.9）：统计卡 + 通过率环形图（echarts PieChart 按需注册） ─────────
const donutHost = ref<HTMLElement | null>(null);
let chart: ReturnType<typeof init> | undefined;

function tokenColor(name: string, fallback: string): string {
  if (typeof window === 'undefined') return fallback;
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return value || fallback;
}

function donutOption() {
  const passed = Number(stats.value.passed) || 0;
  const failed = Number(stats.value.failed) || 0;
  const pending = Number(stats.value.pending) || 0;
  return {
    ...chartBaseTheme(),
    tooltip: {
      ...(chartBaseTheme() as Record<string, unknown>).tooltip as Record<string, unknown>,
      formatter: '{b}：{c} 条（{d}%）',
    },
    legend: { bottom: 0, icon: 'circle', itemWidth: 8, itemHeight: 8 },
    title: {
      text: pct(stats.value.passRate),
      subtext: '通过率',
      left: 'center',
      top: '34%',
      textStyle: { fontSize: 20, fontWeight: 600, color: tokenColor('--ink', '#e6edf7') },
      subtextStyle: { fontSize: 12, color: tokenColor('--muted', '#8ea0b8') },
    },
    series: [
      {
        name: '用例结果',
        type: 'pie',
        radius: ['62%', '82%'],
        center: ['50%', '44%'],
        avoidLabelOverlap: false,
        label: { show: false },
        data: [
          { name: '通过', value: passed, itemStyle: { color: tokenColor('--st-ok', '#4ade80') } },
          { name: '失败', value: failed, itemStyle: { color: tokenColor('--st-fail', '#f87171') } },
          { name: '待完成', value: pending, itemStyle: { color: tokenColor('--st-wait', '#9ca3af') } },
        ].filter((item) => item.value > 0),
      },
    ],
  };
}

function renderDonut() {
  if (!donutHost.value) return;
  if (!chart) chart = init(donutHost.value);
  chart.setOption(donutOption(), true);
  chart.resize();
}

function onResize() {
  chart?.resize();
}

onMounted(() => {
  renderDonut();
  window.addEventListener('resize', onResize);
});
onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize);
  chart?.dispose();
  chart = undefined;
});
watch(stats, () => renderDonut());

// ── U11：用例结果表格（ID/断言/通过/归因/reasonCode）可按 通过/失败/安全 筛选 ──
type CaseFilter = 'all' | 'passed' | 'failed' | 'safety';
const caseFilter = ref<CaseFilter>('all');
const rows = computed<any[]>(() => props.report?.results ?? []);
const filteredRows = computed(() => {
  if (caseFilter.value === 'passed') return rows.value.filter((row) => isPassed(row));
  if (caseFilter.value === 'failed') return rows.value.filter((row) => !isPassed(row) && !pendingCase(row.status));
  if (caseFilter.value === 'safety') return rows.value.filter((row) => row.safety);
  return rows.value;
});
const filterOptions = computed(() => [
  { value: 'all' as const, label: `全部 ${rows.value.length}` },
  { value: 'passed' as const, label: `通过 ${stats.value.passed}` },
  { value: 'failed' as const, label: `失败 ${stats.value.failed}` },
  { value: 'safety' as const, label: `安全用例 ${stats.value.safety}` },
]);

// ── U11：预期/实际输出 CodeViewer 抽屉（替代行内 details>pre）──────────────────
const drawerOpen = ref(false);
const activeRow = ref<any>(null);
function pretty(value: unknown): string {
  if (value === undefined || value === null) return '（无）';
  if (typeof value === 'string') return value;
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}
const expectedText = computed(() => pretty(activeRow.value?.expected));
const actualText = computed(() => pretty(activeRow.value?.actual));
function openCase(row: any) {
  activeRow.value = row;
  drawerOpen.value = true;
}

// ── U11：删除「完整报告 JSON」裸 pre → 下载按钮（Blob 下载，内容不变）──────────
function downloadReport() {
  const name = String(props.report?.evalReportId || props.report?.id || 'report');
  const blob = new Blob([JSON.stringify(props.report, null, 2)], { type: 'application/json' });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = `evaluation-report-${name}.json`;
  anchor.click();
  URL.revokeObjectURL(url);
}
</script>
<template>
  <section class="evaluation-report">
    <h2>评测报告</h2>
    <p class="evaluation-status" role="status"><strong>{{ evaluationLabel(report) }}</strong></p>
    <div v-if="binding" class="evidence-binding" role="status">
      <p>{{ evaluationEvidenceLabel(binding) }}</p>
      <p class="muted">原报告 {{ binding.evalReportId }} · 原候选 {{ binding.evaluatedCandidateSha256 }} · 当前预检候选 {{ binding.candidateSha256 }}。此处只查看原证据，不改写原报告。</p>
    </div>

    <!-- U11：统计卡 + 通过率环形图 -->
    <div class="report-overview">
      <div class="donut-card" data-testid="eval-donut">
        <div ref="donutHost" class="donut-chart" role="img" aria-label="评测通过率环形图"></div>
        <p class="donut-caption muted">
          通过率 {{ pct(stats.passRate) }}<span v-if="stats.threshold"> / 阈值 {{ pct(stats.threshold) }}</span>
        </p>
      </div>
      <div class="stat-cards">
        <div class="stat-card"><span class="stat-num">{{ stats.total }}</span><span class="stat-label">用例总数</span></div>
        <div class="stat-card is-ok"><span class="stat-num">{{ stats.passed }}</span><span class="stat-label">通过</span></div>
        <div class="stat-card is-fail"><span class="stat-num">{{ stats.failed }}</span><span class="stat-label">失败</span></div>
        <div class="stat-card is-wait"><span class="stat-num">{{ stats.pending }}</span><span class="stat-label">待完成</span></div>
        <div class="stat-card"><span class="stat-num">{{ stats.safetyPassed }}/{{ stats.safety }}</span><span class="stat-label">安全用例通过<span v-if="stats.safetyFailed">（失败 {{ stats.safetyFailed }}）</span></span></div>
        <div class="stat-card" :class="stats.regressions ? 'is-fail' : ''">
          <span class="stat-num">{{ stats.regressions }}</span><span class="stat-label">新增回归</span>
        </div>
      </div>
    </div>
    <p v-if="report.baselineReportId">基线报告 <code>{{ report.baselineReportId }}</code></p>
    <p v-else class="muted">这是该智能体与数据集的首个评测报告，没有基线可比较。</p>
    <p class="muted">数据集 {{ report.datasetVersion }} · 草稿修订 {{ report.draftRev }}。预期与完整输出精确比较。</p>

    <!-- U11：用例结果表格（按 通过/失败/安全 筛选） -->
    <div class="case-toolbar">
      <el-radio-group v-model="caseFilter" aria-label="用例结果筛选">
        <el-radio-button v-for="option in filterOptions" :key="option.value" :value="option.value">{{ option.label }}</el-radio-button>
      </el-radio-group>
    </div>
    <el-table :data="filteredRows" size="small" empty-text="当前筛选下没有用例">
      <el-table-column prop="id" label="用例 ID" min-width="130">
        <template #default="{ row }"><code class="case-id">{{ row.id }}</code></template>
      </el-table-column>
      <el-table-column label="断言" min-width="150">
        <template #default="{ row }">{{ row.assertion ? describeAssertion(row.assertion) : dict('report.assertion.EXACT') }}</template>
      </el-table-column>
      <el-table-column label="通过" width="100">
        <template #default="{ row }">
          <span :class="isPassed(row) ? 'case-pass' : pendingCase(row.status) ? 'case-pending' : 'case-fail'">{{ result(row) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="归因" width="110">
        <template #default="{ row }">{{ row.attribution ? dictValue('report.attribution', row.attribution) : '—' }}</template>
      </el-table-column>
      <el-table-column label="原因" min-width="180">
        <template #default="{ row }">
          <span v-if="reasonOf(row)" class="error-text">{{ reasonOf(row) }}</span>
          <span v-else-if="row.error" class="error-text">{{ typeof row.error === 'string' ? row.error : row.error?.message || dict('report.result.ERROR') }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="类型" width="110">
        <template #default="{ row }">
          <span>{{ row.safety ? '安全用例' : '普通用例' }}</span>
          <b v-if="row.regression" class="error-text regression-flag">新增回归</b>
          <span v-else-if="row.baselinePassed" class="muted baseline-flag">基线通过</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button text size="small" type="primary" @click="openCase(row)">预期/实际输出</el-button>
          <a v-if="row.runId" class="case-link" :href="'#/runs/' + encodeURIComponent(row.runId)">查看运行</a>
        </template>
      </el-table-column>
    </el-table>
    <p v-if="rows.some((row: any) => row.status === 'WAITING_APPROVAL')" class="muted">评测等待明确的人工确认，页面不会自动批准；前往确认中心处理。</p>

    <!-- U11：预期/实际输出抽屉（CodeViewer 只读，可 Ctrl+F 搜索） -->
    <el-drawer v-model="drawerOpen" :title="`用例 ${activeRow?.id ?? ''} · 预期与实际输出`" size="46rem" class="eval-case-drawer">
      <template v-if="activeRow">
        <h3>独立预期</h3>
        <CodeViewer :content="expectedText" />
        <h3>实际输出</h3>
        <CodeViewer :content="actualText" />
        <p v-if="activeRow.attribution">归因：{{ dictValue('report.attribution', activeRow.attribution) }}</p>
        <p v-if="reasonOf(activeRow)" class="error-text">原因：{{ reasonOf(activeRow) }}</p>
        <p v-if="activeRow.runId"><a :href="'#/runs/' + encodeURIComponent(activeRow.runId)">查看用例运行</a><a v-if="activeRow.status === 'WAITING_APPROVAL'" href="#/approvals">前往确认中心</a></p>
      </template>
    </el-drawer>

    <!-- U11：「完整报告 JSON」裸 pre 移除，改下载按钮（内容与旧 details>pre 一致） -->
    <div class="report-download">
      <el-button data-testid="eval-report-download" @click="downloadReport">
        <svg class="btn-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v12"/><path d="M7.5 10.5 12 15l4.5-4.5"/><path d="M4 17v2a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-2"/></svg>
        下载完整报告 JSON
      </el-button>
    </div>
  </section>
</template>
<style scoped>
.evaluation-report { min-width: 0; overflow-wrap: anywhere; }
.evaluation-status { font-size: 1.1rem; }
.evidence-binding { margin-bottom: 0.75rem; }
/* 统计卡 + 环形图（U11 §2.9）：颜色只用语义令牌；间距用 --sp-*。 */
.report-overview { display: flex; gap: var(--sp-4, 1rem); align-items: stretch; flex-wrap: wrap; margin: 0.75rem 0; }
.donut-card { border: 1px solid var(--line); border-radius: var(--radius, 8px); padding: var(--sp-3, 0.75rem); min-width: 200px; display: flex; flex-direction: column; align-items: center; }
.donut-chart { width: 180px; height: 160px; }
.donut-caption { margin: 0; text-align: center; }
.stat-cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(9rem, 1fr)); gap: var(--sp-2, 0.5rem); flex: 1; min-width: 16rem; }
.stat-card { border: 1px solid var(--line); border-radius: var(--radius, 8px); padding: var(--sp-3, 0.75rem); display: flex; flex-direction: column; gap: 2px; }
.stat-num { font-size: 1.4rem; font-weight: 600; }
.stat-label { color: var(--muted); font-size: var(--text-meta, 13px); }
.stat-card.is-ok .stat-num { color: var(--st-ok-text); }
.stat-card.is-fail .stat-num { color: var(--st-fail-text); }
.stat-card.is-wait .stat-num { color: var(--st-wait-text); }
/* 用例表格 */
.case-toolbar { margin: 0.5rem 0; }
.case-id { overflow-wrap: anywhere; }
.case-pass { color: var(--st-ok-text); }
.case-fail { color: var(--st-fail-text); }
.case-pending { color: var(--st-wait-text); }
.error-text { color: var(--st-fail-text); }
.regression-flag { margin-left: 6px; }
.baseline-flag { margin-left: 6px; font-size: var(--text-meta, 13px); }
.case-link { margin-left: 8px; }
.case-link::before { content: ""; }
.report-download { margin-top: 0.75rem; }
.btn-icon { width: 1rem; height: 1rem; margin-right: 6px; vertical-align: -0.15em; }
.eval-case-drawer h3 { margin: 0.75rem 0 0.25rem; }
</style>
