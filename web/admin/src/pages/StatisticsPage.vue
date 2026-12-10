<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { RouterLink } from "vue-router";
import PageHeader from "../PageHeader.vue";
import StatisticsPanel from "../StatisticsPanel.vue";
import EmptyState from "../../../shared/components/EmptyState.vue";
import ErrorBanner from "../../../shared/components/ErrorBanner.vue";
import TableSkeleton from "../../../shared/components/TableSkeleton.vue";
import { init, chartBaseTheme } from "../../../shared/chart";
import { useApi, useAuth } from "../../../shared/api";
import { usePageTitle } from "../usePageOperation";
import { count, percent } from "./operations-admin";
import {
  confirmationStats,
  durationLabel,
  fillTrendBuckets,
  modelEntryLabel,
  modelTokenLabel,
  sourceAvailable,
  sourceReason,
  type ConfirmationCounts,
  type EvaluationPoint,
  type ModelUsageRow,
  type SkillTopRow,
  type TrendPoint,
} from "./statistics-portrait";

usePageTitle(() => "统计分析");

// U15（统计页五组卡）：ADMIN 全量；OPERATOR 只读（V131 §3：statistics=platform.admin
// 的 OPERATOR 只读口径——本页无任何写/导出/处置操作，卡⑤确认中心计数对 OPERATOR
// 不可达时如实标注）。历史"统计查询与快照"面板保留给 ADMIN（既有能力不回退）。
const auth = useAuth();
const api = useApi();
const canView = computed(
  () => auth.roles.includes("ADMIN") || auth.roles.includes("OPERATOR"),
);
const isAdmin = computed(() => auth.can("admin"));

const days = ref<7 | 30>(7);
const busy = ref(false);
const error = ref("");
const trace = ref("");
const portrait = ref<any>(null);
const trend = ref<any>(null);
const trendFailed = ref(false);
const confirmCounts = ref<ConfirmationCounts | null>(null);
const confirmCountsAvailable = ref(true);
const auditRows = ref<any[]>([]);

async function load() {
  if (!canView.value || busy.value) return;
  busy.value = true;
  error.value = "";
  trace.value = "";
  trendFailed.value = false;
  try {
    portrait.value = await api(`/admin/statistics/portrait?days=${days.value}`);
  } catch (e: any) {
    error.value = e.message || "统计数据读取失败";
    trace.value = e.traceId || "";
  } finally {
    busy.value = false;
  }
  // 卡①：运行量趋势（engine 权威聚合）。趋势源不可用不拖垮其余四卡（降级提示）。
  try {
    trend.value = await api(`/admin/operations/trend?hours=24&days=${days.value}`);
  } catch {
    trend.value = null;
    trendFailed.value = true;
  }
  // 卡⑤：确认中心 counts（OPERATOR 无该读取权限，403 时降级为提示）与审计行（配对推导）。
  try {
    confirmCounts.value = await api("/admin/confirmation-center/counts");
    confirmCountsAvailable.value = true;
  } catch {
    confirmCounts.value = null;
    confirmCountsAvailable.value = false;
  }
  try {
    const rows = await api("/admin/audit");
    auditRows.value = Array.isArray(rows) ? rows : [];
  } catch {
    auditRows.value = [];
  }
}

// ①运行量与成功率（天粒度；空桶补零、缺成功率如实断点）。
const runTrend = computed(() =>
  fillTrendBuckets(trend.value?.daily as TrendPoint[] | undefined, "day"),
);
// ④评测通过率（报告创建日序列；cases=用例数、passRate=通过率）。
const evaluationTrend = computed(() =>
  fillTrendBuckets(
    ((portrait.value?.evaluations?.daily ?? []) as EvaluationPoint[]).map((point) => ({
      bucket: point.date,
      total: point.cases,
      succeeded: point.passed,
      failed: 0,
      successRate: point.passRate,
    })),
    "day",
  ),
);
const skillTop = computed<SkillTopRow[]>(
  () => (portrait.value?.skills?.top as SkillTopRow[] | undefined) ?? [],
);
const modelRows = computed<ModelUsageRow[]>(
  () => (portrait.value?.models?.byEntry as ModelUsageRow[] | undefined) ?? [],
);
const confirmRows = computed(() =>
  confirmationStats(confirmCounts.value, auditRows.value),
);
const totalModelCalls = computed(() =>
  modelRows.value.reduce((sum, row) => sum + (Number(row.calls) || 0), 0),
);

// ── 图表（LineChart 双序列 + PieChart 用量占比；主题经 chartBaseTheme 解析语义令牌）──
const runHost = ref<HTMLElement | null>(null);
const evalHost = ref<HTMLElement | null>(null);
const pieHost = ref<HTMLElement | null>(null);
let runChart: ReturnType<typeof init> | undefined;
let evalChart: ReturnType<typeof init> | undefined;
let pieChart: ReturnType<typeof init> | undefined;

function tokenColor(name: string, fallback: string): string {
  if (typeof window === "undefined") return fallback;
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return value || fallback;
}

function lineOption(filled: ReturnType<typeof fillTrendBuckets>, volumeName: string) {
  const base = chartBaseTheme();
  return {
    ...base,
    tooltip: { ...(base.tooltip as Record<string, unknown>), trigger: "axis" },
    legend: { bottom: 0, icon: "circle", itemWidth: 8, itemHeight: 8 },
    grid: { left: 48, right: 48, top: 24, bottom: 48 },
    xAxis: { type: "category", data: filled.labels, boundaryGap: false },
    yAxis: [
      { type: "value", minInterval: 1, axisLabel: { color: tokenColor("--muted", "#8ea0b8") } },
      {
        type: "value",
        min: 0,
        max: 1,
        axisLabel: { color: tokenColor("--muted", "#8ea0b8"), formatter: (v: number) => `${Math.round(v * 100)}%` },
        splitLine: { show: false },
      },
    ],
    series: [
      {
        name: volumeName,
        type: "line",
        smooth: true,
        showSymbol: false,
        data: filled.volumes,
        itemStyle: { color: tokenColor("--st-run", "#38bdf8") },
      },
      {
        name: "成功率",
        type: "line",
        smooth: true,
        showSymbol: false,
        yAxisIndex: 1,
        connectNulls: false,
        data: filled.rates,
        itemStyle: { color: tokenColor("--st-ok", "#4ade80") },
      },
    ],
  };
}

function pieOption() {
  const base = chartBaseTheme();
  return {
    ...base,
    tooltip: {
      ...(base.tooltip as Record<string, unknown>),
      formatter: "{b}：{c} 次（{d}%）",
    },
    legend: { type: "scroll", bottom: 0, icon: "circle", itemWidth: 8, itemHeight: 8 },
    series: [
      {
        name: "模型调用占比",
        type: "pie",
        radius: ["42%", "68%"],
        center: ["50%", "44%"],
        label: { show: false },
        data: modelRows.value.slice(0, 10).map((row) => ({
          name: modelEntryLabel(row),
          value: Number(row.calls) || 0,
        })),
      },
    ],
  };
}

function render(option: Record<string, unknown>, host: HTMLElement, chart?: ReturnType<typeof init>) {
  const instance = chart ?? init(host);
  instance.setOption(option, true);
  instance.resize();
  return instance;
}

function renderCharts() {
  if (runHost.value) runChart = render(lineOption(runTrend.value, "运行量"), runHost.value, runChart);
  if (evalHost.value)
    evalChart = render(lineOption(evaluationTrend.value, "用例数"), evalHost.value, evalChart);
  if (pieHost.value && modelRows.value.length)
    pieChart = render(pieOption(), pieHost.value, pieChart);
}

function onResize() {
  runChart?.resize();
  evalChart?.resize();
  pieChart?.resize();
}

// flush:post——数据到达与 v-else 分支 DOM 挂载同一 flush 周期，pre 触发时 ref 尚为 null。
watch([runTrend, evaluationTrend, modelRows], () => renderCharts(), { flush: "post" });
onMounted(() => {
  void load();
  // 非 DOM 环境（SSR/node 测试）跳过 resize 监听，与 chart.ts 同一可调用口径。
  if (typeof window !== "undefined") window.addEventListener("resize", onResize);
});
onBeforeUnmount(() => {
  if (typeof window !== "undefined") window.removeEventListener("resize", onResize);
  runChart?.dispose();
  evalChart?.dispose();
  pieChart?.dispose();
  runChart = evalChart = pieChart = undefined;
});

const panel = ref<InstanceType<typeof StatisticsPanel>>();
</script>

<template>
  <PageHeader
    title="统计分析"
    subtitle="运行画像五组卡：趋势、模型用量、技能调用、评测通过率与确认时效；数据全部来自权威投影。"
    :busy="busy"
    @refresh="load"
  />
  <el-result
    v-if="!canView"
    icon="warning"
    title="需要统计查看权限"
    sub-title="请使用 ADMIN 角色，或以 OPERATOR（只读）身份查看平台统计。"
  />
  <template v-else>
    <ErrorBanner :error="error" :trace="trace" />
    <div class="panel portrait-toolbar">
      <div>
        <strong>时间范围</strong>
        <span class="muted">运行按开始时间、评测按报告创建时间、技能/模型按各自台账时间纳入。</span>
      </div>
      <el-radio-group v-model="days" aria-label="统计时间范围" @change="load">
        <el-radio-button :value="7">最近 7 天</el-radio-button>
        <el-radio-button :value="30">最近 30 天</el-radio-button>
      </el-radio-group>
    </div>

    <el-skeleton v-if="busy && !portrait" class="panel" :rows="8" animated />
    <TableSkeleton v-else-if="busy" />
    <template v-else-if="portrait">
      <!-- ①运行量与成功率趋势（复用运行中心聚合 /admin/operations/trend） -->
      <div class="panel">
        <div class="row">
          <h2>运行量与成功率趋势</h2>
          <span class="muted">
            最近 {{ days }} 天按日聚合<template v-if="!trendFailed">
              · 共 {{ count(runTrend.totalRuns) }} 次运行</template
            >
          </span>
          <RouterLink class="drill" to="/runs">查看运行列表 →</RouterLink>
        </div>
        <p v-if="trendFailed" class="muted" role="alert">
          运行趋势来源暂不可用（运行时聚合端点不可达），其余统计卡不受影响。
        </p>
        <template v-else-if="runTrend.labels.length">
          <div ref="runHost" class="portrait-chart" aria-label="运行量与成功率趋势图" />
          <p class="muted">成功率的分母=当日已完成（成功/失败/取消）运行；空档日不绘制成功率。</p>
        </template>
        <EmptyState v-else variant="create" description="时间范围内没有运行记录" action-text="" />
      </div>

      <div class="portrait-grid">
        <!-- ②模型用量（model-gateway 计量台账按条目聚合） -->
        <div class="panel">
          <div class="row">
            <h2>模型用量</h2>
            <span class="muted">按模型条目 · 共 {{ count(totalModelCalls) }} 次发送</span>
            <RouterLink class="drill" to="/model/management">查看模型条目 →</RouterLink>
          </div>
          <template v-if="sourceAvailable(portrait.models)">
            <div v-if="modelRows.length" class="portrait-split">
              <div ref="pieHost" class="portrait-chart small" aria-label="模型调用占比图" />
              <el-table :data="modelRows" size="small" max-height="260">
                <el-table-column label="模型条目" min-width="150">
                  <template #default="{ row }">{{ modelEntryLabel(row) }}</template>
                </el-table-column>
                <el-table-column label="调用" width="80" class-name="tabular-nums">
                  <template #default="{ row }">{{ count(row.calls) }}</template>
                </el-table-column>
                <el-table-column label="Token" min-width="130" class-name="tabular-nums">
                  <template #default="{ row }">{{ modelTokenLabel(row) }}</template>
                </el-table-column>
              </el-table>
            </div>
            <EmptyState
              v-else
              variant="create"
              description="时间范围内没有模型发送记录"
              action-text=""
            />
          </template>
          <EmptyState
            v-else
            variant="error"
            :description="`模型用量来源暂不可用：${sourceReason(portrait.models)}`"
            action-text="刷新重试"
            @action="load"
          />
        </div>

        <!-- ③技能调用 TopN（skill-registry execution_fact，与技能统计页同源） -->
        <div class="panel">
          <div class="row">
            <h2>技能调用 Top 10</h2>
            <span class="muted">按逻辑调用次数</span>
          </div>
          <template v-if="sourceAvailable(portrait.skills)">
            <el-table v-if="skillTop.length" :data="skillTop" size="small" max-height="260">
              <el-table-column label="#" width="44" class-name="tabular-nums">
                <template #default="{ $index }">{{ $index + 1 }}</template>
              </el-table-column>
              <el-table-column label="技能" min-width="160">
                <template #default="{ row }">
                  <RouterLink :to="`/skills/${encodeURIComponent(row.skillCode)}`">
                    {{ row.skillCode }}
                  </RouterLink>
                </template>
              </el-table-column>
              <el-table-column label="调用" width="80" class-name="tabular-nums">
                <template #default="{ row }">{{ count(row.calls) }}</template>
              </el-table-column>
              <el-table-column label="成功率" width="90">
                <template #default="{ row }">{{ percent(row.successRate) }}</template>
              </el-table-column>
            </el-table>
            <EmptyState v-else variant="create" description="时间范围内没有技能调用记录" action-text="" />
          </template>
          <EmptyState
            v-else
            variant="error"
            :description="`技能统计来源暂不可用：${sourceReason(portrait.skills)}`"
            action-text="刷新重试"
            @action="load"
          />
        </div>
      </div>

      <div class="portrait-grid">
        <!-- ④评测通过率趋势（monitor 报告表按日序列） -->
        <div class="panel">
          <div class="row">
            <h2>评测通过率趋势</h2>
            <span class="muted">按报告创建日聚合用例结果</span>
            <RouterLink class="drill" to="/evaluations">查看评测报告 →</RouterLink>
          </div>
          <div ref="evalHost" class="portrait-chart" aria-label="评测通过率趋势图" />
          <p class="muted">通过率=当日报告中 passed=true 用例占比；未产生用例的日期不绘制。</p>
        </div>

        <!-- ⑤确认处理时效（确认中心 counts + 审计配对推导） -->
        <div class="panel">
          <div class="row">
            <h2>确认处理时效</h2>
            <span class="muted">存量待办 + 审计推导平均处理时长</span>
            <RouterLink class="drill" to="/approvals">前往确认中心 →</RouterLink>
          </div>
          <p v-if="!confirmCountsAvailable" class="muted warn-note">
            当前账号没有确认中心读取权限：待办计数不可用（确认中心仅 ADMIN/APPROVER/BUILDER 可读）。
          </p>
          <el-table :data="confirmRows" size="small">
            <el-table-column label="确认类型" min-width="110">
              <template #default="{ row }">
                <span :title="row.hint">{{ row.label }}</span>
              </template>
            </el-table-column>
            <el-table-column label="存量待办" width="100" class-name="tabular-nums">
              <template #default="{ row }">{{ row.pending == null ? "—" : count(row.pending) }}</template>
            </el-table-column>
            <el-table-column label="窗口内完成" width="110" class-name="tabular-nums">
              <template #default="{ row }">{{ row.paired == null ? "—" : count(row.paired) }}</template>
            </el-table-column>
            <el-table-column label="平均处理时长" min-width="120">
              <template #default="{ row }">{{ durationLabel(row.averageMinutes) }}</template>
            </el-table-column>
          </el-table>
          <p class="muted">
            平均处理时长由审计流中 APPROVAL_RECORDED→APPROVAL_DONE 配对推导（高风险确认）；
            发布评审/计划确认/草稿记忆的受理事实不在运行审计流内，如实不给值。
          </p>
        </div>
      </div>

      <!-- 既有能力不回退：历史统计查询与快照（ADMIN）保留在折叠区。 -->
      <el-collapse v-if="isAdmin" class="panel portrait-legacy">
        <el-collapse-item title="历史统计查询与快照（管理员）" name="legacy">
          <StatisticsPanel ref="panel" />
        </el-collapse-item>
      </el-collapse>
    </template>
  </template>
</template>

<style scoped>
.portrait-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
  flex-wrap: wrap;
}
.portrait-toolbar .muted {
  margin-left: 0.6rem;
}
.portrait-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 1.5rem;
}
.portrait-chart {
  width: 100%;
  height: 240px;
}
.portrait-chart.small {
  height: 220px;
}
.portrait-split {
  display: grid;
  grid-template-columns: 1fr 1.2fr;
  gap: 1rem;
  align-items: start;
}
.drill {
  margin-left: auto;
  white-space: nowrap;
}
.warn-note {
  margin: 0 0 0.5rem;
}
.portrait-legacy {
  padding: 0.5rem 1rem;
}
@media (max-width: 800px) {
  .portrait-grid,
  .portrait-split {
    grid-template-columns: 1fr;
  }
}
</style>
