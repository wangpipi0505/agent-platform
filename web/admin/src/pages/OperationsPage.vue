<script setup lang="ts">
import ErrorMessage from "../../../shared/components/ErrorMessage.vue";
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { RouterLink } from "vue-router";
import { init, chartBaseTheme } from "../../../shared/chart";
import { useApi, useAuth } from "../../../shared/api";
import PageHeader from "../PageHeader.vue";
import { usePageTitle } from "../usePageOperation";
import {
  alertStatusLabel,
  checkType,
  count,
  millis,
  percent,
  severityView,
  timeLabel,
  windowLabel,
} from "./operations-admin";
import { fillTrendBuckets, type TrendPoint } from "./statistics-portrait";

usePageTitle(() => "运行中心");

const api = useApi();
const auth = useAuth();
const windowMinutes = ref(1440);
const overview = ref<any>(null);
const alerts = ref<any[]>([]);
const error = ref("");
const trace = ref("");
const busy = ref(false);
const evaluating = ref(false);
const acknowledging = ref("");
const purgeConfirm = ref("");
const purgeResult = ref("");
const purging = ref(false);

const runs = computed(() => overview.value?.runs || {});
const checks = computed<any[]>(() => overview.value?.checks || []);
const openAlerts = computed(() => overview.value?.openAlerts ?? 0);
const failureRate = computed(() => runs.value.runs?.failureRate);

// —— U15-01 趋势卡：24h 运行量/成功率双序列折线（engine 权威聚合，独立容错）——
const trendBusy = ref(false);
const trendFailed = ref(false);
const trend = ref<any>(null);
const hourlyTrend = computed(() =>
  fillTrendBuckets(trend.value?.hourly as TrendPoint[] | undefined, "hour"),
);

async function loadTrend() {
  trendBusy.value = true;
  trendFailed.value = false;
  try {
    trend.value = await api("/admin/operations/trend?hours=24&days=1");
  } catch {
    // 趋势是增量能力：失败不拖垮运行中心既有五卡，卡片内如实提示。
    trendFailed.value = true;
  } finally {
    trendBusy.value = false;
  }
}

// —— U15-01 待处理告警卡：计数卡片化 + 直达处置（滚动到告警表）——
const alertsPanel = ref<HTMLElement | null>(null);
const openAlertCount = computed(
  () => alerts.value.filter((row) => row?.status === "OPEN").length,
);
function goToAlerts() {
  alertsPanel.value?.scrollIntoView({ behavior: "smooth", block: "start" });
}

async function load() {
  if (!auth.can("admin") || busy.value) return;
  busy.value = true;
  error.value = "";
  trace.value = "";
  try {
    const [snapshot, rows] = await Promise.all([
      api(`/admin/operations/overview?windowMinutes=${windowMinutes.value}`),
      api("/admin/operations/alerts"),
    ]);
    overview.value = snapshot;
    alerts.value = Array.isArray(rows) ? rows : [];
  } catch (e: any) {
    error.value = e.message || "运行中心数据读取失败";
    trace.value = e.traceId || "";
  } finally {
    busy.value = false;
  }
  void loadTrend();
}

async function evaluate() {
  if (evaluating.value || busy.value || !auth.can("admin")) return;
  evaluating.value = true;
  error.value = "";
  try {
    const rows = await api(
      `/admin/operations/alerts/evaluate?windowMinutes=${windowMinutes.value}`,
      "POST",
    );
    alerts.value = Array.isArray(rows) ? rows : [];
    await load();
  } catch (e: any) {
    error.value = e.message || "告警评估失败";
    trace.value = e.traceId || "";
  } finally {
    evaluating.value = false;
  }
}

async function acknowledge(id: string) {
  if (acknowledging.value || !auth.can("admin")) return;
  acknowledging.value = id;
  error.value = "";
  try {
    await api(`/admin/operations/alerts/${encodeURIComponent(id)}/ack`, "POST");
    alerts.value = await api("/admin/operations/alerts");
    await load();
  } catch (e: any) {
    error.value = e.message || "确认告警失败";
    trace.value = e.traceId || "";
  } finally {
    acknowledging.value = "";
  }
}

async function purge() {
  if (purging.value || purgeConfirm.value !== "PURGE") return;
  purging.value = true;
  error.value = "";
  purgeResult.value = "";
  try {
    const result = await api(
      `/admin/operations/retention/purge?confirm=${encodeURIComponent(purgeConfirm.value)}`,
      "POST",
    );
    purgeResult.value = `已清理 ${count(result?.snapshotsDeleted)} 份统计快照、${count(
      result?.alertsDeleted,
    )} 条历史告警。`;
    purgeConfirm.value = "";
    await load();
  } catch (e: any) {
    error.value = e.message || "清理失败";
    trace.value = e.traceId || "";
  } finally {
    purging.value = false;
  }
}

// —— U15-01 趋势折线渲染（LineChart 按需注册；配色经 chartBaseTheme 解析语义令牌）——
const trendHost = ref<HTMLElement | null>(null);
let trendChart: ReturnType<typeof init> | undefined;

function tokenColor(name: string, fallback: string): string {
  if (typeof window === "undefined") return fallback;
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  return value || fallback;
}

function trendOption() {
  const base = chartBaseTheme();
  const filled = hourlyTrend.value;
  return {
    ...base,
    tooltip: { ...(base.tooltip as Record<string, unknown>), trigger: "axis" },
    legend: { bottom: 0, icon: "circle", itemWidth: 8, itemHeight: 8 },
    grid: { left: 44, right: 44, top: 20, bottom: 48 },
    xAxis: { type: "category", data: filled.labels, boundaryGap: false },
    yAxis: [
      { type: "value", minInterval: 1 },
      {
        type: "value",
        min: 0,
        max: 1,
        axisLabel: {
          color: tokenColor("--muted", "#8ea0b8"),
          formatter: (value: number) => `${Math.round(value * 100)}%`,
        },
        splitLine: { show: false },
      },
    ],
    series: [
      {
        name: "运行量",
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

function renderTrend() {
  if (!trendHost.value || trendFailed.value || hourlyTrend.value.labels.length === 0) return;
  if (!trendChart) trendChart = init(trendHost.value);
  trendChart.setOption(trendOption(), true);
  trendChart.resize();
}

function onResize() {
  trendChart?.resize();
}

// flush:post——数据到达与趋势卡 DOM 挂载同一 flush 周期，pre 触发时 ref 尚为 null。
watch(hourlyTrend, () => renderTrend(), { flush: "post" });
onMounted(() => {
  load();
  // 非 DOM 环境（SSR/node 测试）跳过 resize 监听，与 chart.ts 同一可调用口径。
  if (typeof window !== "undefined") window.addEventListener("resize", onResize);
});
onBeforeUnmount(() => {
  if (typeof window !== "undefined") window.removeEventListener("resize", onResize);
  trendChart?.dispose();
  trendChart = undefined;
});
</script>

<template>
  <PageHeader
    title="运行中心"
    subtitle="指标读取运行权威库；服务健康是实时探测；告警只在管理员评估后落库。"
    :busy="busy"
    @refresh="load"
  >
    <template #actions>
      <el-button type="primary" :loading="evaluating" :disabled="busy" @click="evaluate">
        评估告警
      </el-button>
    </template>
  </PageHeader>

  <el-result
    v-if="!auth.can('admin')"
    icon="warning"
    title="需要管理员权限"
    sub-title="请使用具有 ADMIN 角色的账号查看运行中心。"
  />

  <template v-else>
    <div class="ops-toolbar panel">
      <div>
        <strong>统计窗口</strong>
        <span class="muted">运行按开始时间、模型与工具按调用时间纳入。</span>
      </div>
      <el-select v-model="windowMinutes" style="width: 9rem" aria-label="统计窗口" @change="load">
        <el-option label="最近 15 分钟" :value="15" />
        <el-option label="最近 1 小时" :value="60" />
        <el-option label="最近 6 小时" :value="360" />
        <el-option label="最近 24 小时" :value="1440" />
      </el-select>
    </div>

    <ErrorMessage :error="error" :trace="trace" />

    <el-skeleton v-if="busy && !overview" class="panel" :rows="8" animated />

    <template v-else-if="overview">
      <div class="panel ops-summary">
        <div>
          <span class="muted">检查时间</span>
          <strong>{{ timeLabel(overview.checkedAt) }}</strong>
        </div>
        <div>
          <span class="muted">窗口</span>
          <strong>{{ windowLabel(overview.windowMinutes) }}</strong>
        </div>
        <!-- U15-01 待处理告警卡：计数卡片化+直达处置（滚动到告警表并确认）。 -->
        <button
          type="button"
          class="alert-card"
          :class="{ 'alert-card--open': openAlerts > 0 }"
          :aria-label="`待处理告警 ${openAlerts} 条，直达处置`"
          @click="goToAlerts"
        >
          <span class="muted">待处理告警</span>
          <strong :class="{ danger: openAlerts > 0 }">{{ openAlerts }}</strong>
          <span class="alert-card__action">{{ openAlerts > 0 ? "直达处置 →" : "暂无待处理" }}</span>
        </button>
        <div>
          <span class="muted">请求追踪号</span>
          <strong class="mono">{{ overview.traceId || "—" }}</strong>
        </div>
      </div>

      <!-- U15-01 趋势卡：24h 运行量/成功率双序列折线（缺数据/来源不可用如实呈现）。 -->
      <div class="panel">
        <div class="row">
          <h2>24 小时运行趋势</h2>
          <span class="muted" v-if="trend?.hourFrom">
            {{ timeLabel(trend.hourFrom) }} → {{ timeLabel(trend.hourTo) }}（按小时聚合）
          </span>
        </div>
        <el-skeleton v-if="trendBusy && !trend" class="trend-skeleton" :rows="4" animated />
        <template v-else-if="trendFailed">
          <p class="muted" role="alert">运行趋势来源暂不可用（不影响上方窗口统计）。</p>
        </template>
        <template v-else-if="hourlyTrend.labels.length">
          <div ref="trendHost" class="trend-chart" aria-label="24小时运行量与成功率趋势图" />
          <p class="muted">成功率分母=该小时已完成（成功/失败/取消）运行；无完成运行的时段不绘制。</p>
        </template>
        <p v-else class="muted">最近 24 小时没有运行记录。</p>
      </div>

      <div class="panel">
        <div class="row">
          <h2>服务健康</h2>
          <span class="muted">实时 GET /actuator/health，4 秒并发上限；点击卡片下钻服务管理。</span>
        </div>
        <div class="health-grid">
          <!-- U15：服务健康卡下钻到服务管理对应行（按服务编码预置搜索）。 -->
          <RouterLink
            v-for="check in checks"
            :key="check.key"
            class="health-card health-card--link"
            :to="{ path: '/services', query: { q: check.key } }"
          >
            <div class="row">
              <strong>{{ check.label }}</strong>
              <el-tag :type="checkType(check.ok)" size="small">
                {{ check.ok ? "正常" : "异常" }}
              </el-tag>
            </div>
            <p>{{ check.detail }}</p>
            <span class="muted">{{ millis(check.latencyMs) }}</span>
          </RouterLink>
        </div>
        <p v-if="overview.sourceError" class="error" role="alert">
          {{ overview.sourceError }}：运行指标不可用，不能据此判断“没有运行”。
        </p>
      </div>

      <div class="panel">
        <div class="row">
          <h2>运行概况</h2>
          <span class="muted" v-if="runs.from">
            窗口 {{ timeLabel(runs.from) }} → {{ timeLabel(runs.to) }}
          </span>
        </div>
        <div class="metric-grid">
          <div class="metric"><span>完成运行</span><strong>{{ count(runs.runs?.completed) }}</strong></div>
          <div class="metric"><span>成功</span><strong>{{ count(runs.runs?.succeeded) }}</strong></div>
          <div class="metric"><span>失败</span><strong class="danger">{{ count(runs.runs?.failed) }}</strong></div>
          <div class="metric"><span>失败率</span><strong>{{ percent(failureRate) }}</strong></div>
          <div class="metric"><span>当前活跃</span><strong>{{ count(runs.active?.active) }}</strong></div>
          <div class="metric"><span>平均耗时</span><strong>{{ millis(runs.runs?.averageDurationMs) }}</strong></div>
          <div class="metric"><span>P95 耗时</span><strong>{{ millis(runs.runs?.p95DurationMs) }}</strong></div>
        </div>
        <p class="muted">失败率只统计已完成（成功/失败/取消）运行；未结束运行单列。</p>
      </div>

      <div class="panel grid-panels">
        <div>
          <h2>模型调用</h2>
          <div class="metric-grid narrow">
            <div class="metric"><span>调用</span><strong>{{ count(runs.model?.calls) }}</strong></div>
            <div class="metric"><span>失败</span><strong class="danger">{{ count(runs.model?.failed) }}</strong></div>
          </div>
        </div>
        <div>
          <h2>工具调用</h2>
          <div class="metric-grid narrow">
            <div class="metric"><span>调用</span><strong>{{ count(runs.tools?.calls) }}</strong></div>
            <div class="metric"><span>失败</span><strong class="danger">{{ count(runs.tools?.failed) }}</strong></div>
            <div class="metric"><span>未知</span><strong>{{ count(runs.tools?.unknown) }}</strong></div>
          </div>
        </div>
      </div>

      <div class="panel">
        <h2>失败归因 Top 5</h2>
        <el-table :data="runs.topErrors || []" empty-text="窗口内没有失败运行">
          <el-table-column prop="semantic" label="语义" min-width="220" />
          <el-table-column prop="count" label="次数" width="100" />
        </el-table>
      </div>

      <div class="panel">
        <h2>最近失败运行</h2>
        <el-table :data="runs.recentFailures || []" empty-text="窗口内没有失败运行">
          <el-table-column label="运行" min-width="220">
            <template #default="{ row }">
              <RouterLink :to="`/runs/${row.runId}`">{{ row.runId }}</RouterLink>
            </template>
          </el-table-column>
          <el-table-column prop="appCode" label="应用" min-width="140" />
          <el-table-column prop="semantic" label="语义" min-width="180" />
          <el-table-column prop="message" label="消息" min-width="260" show-overflow-tooltip />
          <el-table-column label="结束时间" min-width="190">
            <template #default="{ row }">{{ timeLabel(row.endedAt) }}</template>
          </el-table-column>
        </el-table>
      </div>

      <div ref="alertsPanel" class="panel">
        <div class="row">
          <h2>告警</h2>
          <span class="muted">
            只在点击“评估告警”时写入；恢复后自动置为已恢复。告警列表是历史记录，不受上方统计窗口过滤。
          </span>
        </div>
        <el-table :data="alerts" empty-text="尚无告警记录">
          <el-table-column label="级别" width="90">
            <template #default="{ row }">
              <el-tag :type="severityView(row.severity).type" size="small">
                {{ severityView(row.severity).label }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="title" label="告警" min-width="220" />
          <el-table-column prop="detail" label="说明" min-width="300" show-overflow-tooltip />
          <el-table-column label="状态" width="100">
            <template #default="{ row }">{{ alertStatusLabel(row.status) }}</template>
          </el-table-column>
          <el-table-column label="最近发现" min-width="190">
            <template #default="{ row }">{{ timeLabel(row.lastSeenAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="100">
            <template #default="{ row }">
              <el-button
                v-if="row.status === 'OPEN'"
                link
                type="primary"
                :loading="acknowledging === row.id"
                @click="acknowledge(row.id)"
              >
                确认
              </el-button>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="panel">
        <h2>保留与清理</h2>
        <p class="muted">
          统计快照保留 {{ overview.retention?.snapshotDays }} 天，已恢复告警保留
          {{ overview.retention?.alertDays }} 天；到期清理会真实删除数据库行。
        </p>
        <div class="purge-row">
          <el-input
            v-model="purgeConfirm"
            placeholder="输入 PURGE 确认"
            aria-label="输入 PURGE 确认清理"
            style="max-width: 16rem"
          />
          <el-button
            type="danger"
            plain
            :loading="purging"
            :disabled="purgeConfirm !== 'PURGE'"
            @click="purge"
          >
            清理过期数据
          </el-button>
        </div>
        <p v-if="purgeResult" class="success">{{ purgeResult }}</p>
        <p class="muted">
          自动清理每小时运行一次。页面不会把外部 Prometheus/Grafana 冒充为产品能力；指标口径和来源时刻均显示在上方。
        </p>
      </div>
    </template>
  </template>
</template>

<style scoped>
.ops-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
  flex-wrap: wrap;
}
.ops-toolbar .muted {
  margin-left: 0.6rem;
}
.ops-summary {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 1rem;
}
.ops-summary > div {
  display: flex;
  flex-direction: column;
  gap: 0.3rem;
  min-width: 0;
}
.ops-summary strong {
  overflow-wrap: anywhere;
}
.health-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(13rem, 1fr));
  gap: 0.8rem;
}
.health-card {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  padding: 0.8rem;
}
.health-card--link {
  display: block;
  color: inherit;
  text-decoration: none;
  transition: border-color 0.15s ease;
}
.health-card--link:hover {
  border-color: var(--el-color-primary);
}
.health-card p {
  margin: 0.5rem 0;
  overflow-wrap: anywhere;
}
/* U15-01：待处理告警计数卡（按钮语义，键盘可达；有告警时醒目）。 */
.alert-card {
  display: flex;
  flex-direction: column;
  gap: 0.3rem;
  min-width: 0;
  text-align: left;
  background: var(--el-fill-color-lighter);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  padding: 0.6rem 0.8rem;
  cursor: pointer;
  color: inherit;
  font: inherit;
}
.alert-card:hover {
  border-color: var(--el-color-primary);
}
.alert-card--open {
  border-color: var(--el-color-danger);
}
.alert-card__action {
  color: var(--el-text-color-secondary);
  font-size: 0.85rem;
}
.alert-card--open .alert-card__action {
  color: var(--el-color-danger);
}
.trend-chart {
  width: 100%;
  height: 240px;
}
.trend-skeleton {
  height: 200px;
}
.metric-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(8rem, 1fr));
  gap: 0.8rem;
}
.metric-grid.narrow {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}
.metric {
  background: var(--el-fill-color-lighter);
  border-radius: var(--el-border-radius-base);
  padding: 0.8rem;
  display: flex;
  flex-direction: column;
  gap: 0.25rem;
}
.metric span {
  color: var(--el-text-color-secondary);
  font-size: 0.85rem;
}
.metric strong {
  font-size: 1.25rem;
}
.grid-panels {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 1.5rem;
}
.danger {
  color: var(--el-color-danger);
}
.success {
  color: var(--el-color-success);
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 0.85rem;
}
.purge-row {
  display: flex;
  gap: 0.75rem;
  flex-wrap: wrap;
}
@media (max-width: 800px) {
  .ops-summary {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .grid-panels {
    grid-template-columns: 1fr;
  }
}
</style>
