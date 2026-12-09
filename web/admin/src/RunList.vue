<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useApi } from "../../shared/api";
import { record } from "../../shared/run-protocol";
import { useLiveList } from "../../shared/hooks/useLiveList";
import { reasonCodeText } from "../../shared/reason-code-text";
import { dictValue, dictOptions } from "../../shared/dict";
import RunObservation from "./RunObservation.vue";
import PageHeader from "./PageHeader.vue";
import DataPage from "../../shared/components/DataPage.vue";
import EmptyState from "../../shared/components/EmptyState.vue";
import ErrorBanner from "../../shared/components/ErrorBanner.vue";
import StatusTag from "../../shared/components/StatusTag.vue";

// F1-3 样板页①（方案 §7.1 表格页四段高度模型）：RunList 即 RunsPage 的 DataPage 载体——
// 页头/筛选(含已生效筛选 chip 回显)/表格(height=100% 表体滚动)/分页 20/50/100 钉底。
// F2-3（方案 §5.6 运行中心）：数据面改挂 useLiveList 轮询（默认 15s）——状态列实时变色、
// 失败行内联错误摘要列；分页/筛选参数在 fetcher 闭包内读取，total/traceId 由闭包旁路落位，
// 行数据/加载/错误/轮询生命周期全部交给 hook（onUnmounted 清理定时器）。
// D2（U08「筛选变更即查」）：移除「查询」按钮——筛选变更经 300ms 防抖自动查询（与
// CapabilityPackagesPage 同规范），chips 改为筛选值的即时投影（选择后立即回显）；
// 刷新语义由页头 PageHeader 刷新承载（RunsPage 重挂本组件与用量区）。
const props = defineProps<{ appCode?: string; title?: string; subtitle?: string }>();
const emit = defineEmits<{ (e: "refresh"): void }>();
const api = useApi();
type RunRow = {
  runId: string; appCode: string; status?: string; statusLabel?: string; triggerType?: string;
  startedAt?: string; endedAt?: string; durationMs?: number; observation?: unknown;
  error?: unknown; errorSemantic?: string; errorMessage?: string;
};
const total = ref(0);
const page = ref(1);
const size = ref(20);
const trace = ref("");
const filter = reactive({ q: "", status: "", range: [] as string[], appCode: "", packageId: "", routeProfileId: "", toolId: "", releaseId: "", traceId: "" });
// U16：状态域文案/下拉选项全部经 shared/dict（全站唯一映射点）——下拉选项=字典键集合生成
// （字典为模块级静态数据，无需响应式包装），标签经 dictValue 取中文（漏配兜底原值 + console.warn）。
const statuses = dictOptions("run.status");
const statusLabel = (value?: string) => dictValue("run.status", value);
function durationText(row: RunRow) {
  if (row.durationMs != null) return `${row.durationMs} ms`;
  if (row.startedAt && row.endedAt) {
    const ms = new Date(row.endedAt).getTime() - new Date(row.startedAt).getTime();
    return Number.isFinite(ms) && ms >= 0 ? `${ms} ms` : "—";
  }
  return "—";
}
const formatTime = (value?: string) =>
  value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "—";
const traceText = (observation: unknown) => {
  const value = record(observation)?.traceId;
  return typeof value === "string" && value ? value : "未记录";
};
const sourceText = (observation: unknown) => {
  const value = record(observation)?.capabilityPackages;
  return Array.isArray(value) ? `${value.length} 个包来源` : "未记录";
};
const str = (value: unknown) => (typeof value === "string" ? value.trim() : "");
// —— F2-3 失败行内联错误摘要（方案 §5.6：reasonCode+首行错误，仅失败行显示）——
// 字段优先级：errorSemantic / error{reasonCode|code,message}（服务端结构化或演示补形）
// → error 字符串 → errorMessage（既有文本，"CODE: 文本"原样首行）。无详情时如实给占位。
const failureOf = (row: RunRow): { code: string; text: string } | null => {
  if (row.status !== "FAILED") return null;
  const err = record(row.error);
  const code = str(row.errorSemantic) || str(err?.reasonCode) || str(err?.code);
  const raw =
    str(err?.message) ||
    (typeof row.error === "string" ? row.error.trim() : "") ||
    str(row.errorMessage);
  const firstLine = raw.split("\n", 1)[0]?.trim() ?? "";
  if (!code && !firstLine) return { code: "FAILED", text: "服务端未返回错误详情" };
  // 既有文本已带 "CODE: " 前缀时不重复拼码。
  if (firstLine.startsWith(`${code}:`) || firstLine.startsWith(`${code}：`))
    return { code, text: firstLine };
  // R-3：已知语义码优先给兜底文案，其次首行错误，最后如实占位。
  return { code: code || "FAILED", text: firstLine || reasonCodeText(code) || "服务端未返回错误详情" };
};
async function fetchPage(): Promise<RunRow[]> {
  const query = new URLSearchParams({ page: String(page.value), size: String(size.value) });
  const appCode = props.appCode || filter.appCode.trim();
  if (appCode) query.set("appCode", appCode);
  if (filter.q) query.set("q", filter.q);
  if (filter.status) query.set("status", filter.status);
  if (filter.range?.[0]) query.set("from", filter.range[0]);
  if (filter.range?.[1]) query.set("to", filter.range[1]);
  for (const key of ["packageId", "routeProfileId", "toolId", "releaseId", "traceId"] as const)
    if (filter[key].trim()) query.set(key, filter[key].trim());
  try {
    const data = await api<{ items: RunRow[]; total: number }>(`/admin/runs/page?${query.toString()}`);
    if (!Array.isArray(data?.items) || typeof data.total !== "number" || !Number.isFinite(data.total))
      throw new Error("运行记录响应不完整，请刷新重试");
    total.value = data.total;
    trace.value = "";
    return data.items;
  } catch (e: unknown) {
    // traceId 旁路落位后原样上抛：错误消息由 hook 统一收口（保留上次数据）。
    if (record(e)?.name !== "AbortError") trace.value = str(record(e)?.traceId);
    throw e;
  }
}
const { rows: items, loading: busy, error, refresh: reload } = useLiveList<RunRow>(fetchPage);
const load = () => reload();
// 失败行摘要一次求值（模板内不重复调用）；轮询换行后随 rows 重算。
const failureSummaries = computed(() => {
  const map = new Map<string, { code: string; text: string }>();
  for (const row of items.value) {
    const summary = failureOf(row);
    if (summary) map.set(row.runId, summary);
  }
  return map;
});
// —— 已生效筛选 chip 回显（方案 §4 DataPage 行）：折叠的高级筛选生效后仍可见、可单个移除。
// D2（U08「筛选变更即查」）：chips 改为当前筛选的即时投影（computed）——筛选变更立即回显，
// 查询随 300ms 防抖自动生效，不再需要“查询”时点的快照。
type FilterKey = Exclude<keyof typeof filter, "range">;
type Chip = { key: FilterKey | "rangeFrom" | "rangeTo"; label: string; value: string };
const chipLabels: Record<Chip["key"], string> = {
  q: "运行编码", status: "状态", appCode: "应用", packageId: "能力包",
  routeProfileId: "路线", toolId: "工具", releaseId: "本体发布", traceId: "Trace",
  rangeFrom: "开始日期", rangeTo: "结束日期",
};
const applied = computed<Chip[]>(() => {
  const chips: Chip[] = [];
  const push = (key: Chip["key"], value?: string) => {
    const text = String(value ?? "").trim();
    if (text) chips.push({ key, label: chipLabels[key], value: text });
  };
  push("q", filter.q);
  push("status", filter.status ? statusLabel(filter.status) : "");
  if (!props.appCode) push("appCode", filter.appCode);
  push("packageId", filter.packageId);
  push("routeProfileId", filter.routeProfileId);
  push("toolId", filter.toolId);
  push("releaseId", filter.releaseId);
  push("traceId", filter.traceId);
  push("rangeFrom", filter.range?.[0]);
  push("rangeTo", filter.range?.[1]);
  return chips;
});
function search() {
  page.value = 1;
  error.value = ""; // 换筛选即视为放弃旧错误；新一轮失败由 hook 如实回填。
  void load();
}
// D2：筛选变更即查（300ms 防抖，与 CapabilityPackagesPage 同规范）；移除单个 chip 与
// 「重置筛选/清除全部」只改筛选值，查询统一由本 watch 触发（避免即时+防抖双请求）。
let queryTimer: ReturnType<typeof setTimeout> | undefined;
watch(filter, () => {
  clearTimeout(queryTimer);
  queryTimer = setTimeout(search, 300);
});
function onPage(value: number) {
  page.value = value;
  void load();
}
function onSize(value: number) {
  size.value = value;
  search();
}
function removeChip(chip: Chip) {
  if (chip.key === "rangeFrom" || chip.key === "rangeTo") {
    const range = [...filter.range];
    range[chip.key === "rangeFrom" ? 0 : 1] = "";
    filter.range = range;
  } else {
    filter[chip.key] = "";
  }
  // D2：chips 即时消失（computed 投影），查询由筛选 watch 的 300ms 防抖统一触发。
}
function reset() {
  Object.assign(filter, { q: "", status: "", range: [], appCode: "", packageId: "", routeProfileId: "", toolId: "", releaseId: "", traceId: "" });
  // D2：重置同样走筛选 watch（有实际变更才触发查询；无变更时列表已反映空筛选）。
}
// F2-3：首轮拉取与 15s 轮询由 useLiveList 在装配时启动，卸载时清理定时器；
// 这里只保留 appCode 变化（外部宿主切换上下文）的立即重取。
watch(() => props.appCode, () => { page.value = 1; void load(); });
</script>

<template>
  <DataPage
    :page="page"
    :page-size="size"
    :total="total"
    @update:page="onPage"
    @update:page-size="onSize"
  >
    <template #header>
      <PageHeader
        :title="title || '运行监控'"
        :subtitle="subtitle"
        :busy="busy"
        @refresh="emit('refresh')"
      />
    </template>
    <template #error>
      <ErrorBanner :error="error" :trace="trace" />
    </template>
    <template #filters>
      <!-- 基础 3 字段常显（方案 §4）；D2：无「查询」按钮——筛选变更即查（300ms 防抖），刷新走页头。 -->
      <el-input v-model="filter.q" clearable placeholder="运行编码 / 应用编码" aria-label="运行编码搜索" style="width: 16rem" />
      <el-select v-model="filter.status" clearable placeholder="状态" aria-label="运行状态" style="width: 10rem">
        <el-option v-for="option in statuses" :key="option.value" :value="option.value" :label="option.label" />
      </el-select>
      <el-date-picker v-model="filter.range" type="daterange" value-format="YYYY-MM-DD" start-placeholder="开始日期" end-placeholder="结束日期" style="width: 16rem" />
      <el-button :disabled="busy" @click="reset">重置筛选</el-button>
      <!-- 高级筛选折叠：按应用、能力来源与关联标识 -->
      <details class="observation-filters">
        <summary>按应用、能力来源与关联标识筛选</summary>
        <div class="advanced-fields">
          <el-input v-if="!props.appCode" v-model="filter.appCode" clearable maxlength="128" placeholder="精确应用编码" aria-label="精确应用编码" />
          <el-input v-model="filter.packageId" clearable maxlength="128" placeholder="能力包 packageId" aria-label="能力包标识" />
          <el-input v-model="filter.routeProfileId" clearable maxlength="128" placeholder="路线 routeProfileId" aria-label="路线标识" />
          <el-input v-model="filter.toolId" clearable maxlength="128" placeholder="工具 toolId" aria-label="工具标识" />
          <el-input v-model="filter.releaseId" clearable maxlength="128" placeholder="本体发布 releaseId" aria-label="本体发布标识" />
          <el-input v-model="filter.traceId" clearable maxlength="128" placeholder="关联 traceId" aria-label="关联追踪标识" />
        </div>
        <p class="muted">包与路线按同一冻结来源匹配；工具同时核对实际调用的精确技能版本。本体发布来自本次运行的上下文包记录。</p>
      </details>
    </template>
    <template #chips>
      <el-tag
        v-for="chip in applied"
        :key="chip.key + ':' + chip.value"
        closable
        @close="removeChip(chip)"
      >{{ chip.label }}：{{ chip.value }}</el-tag>
      <el-button v-if="applied.length" text size="small" @click="reset">清除全部</el-button>
    </template>
    <el-table v-loading="busy" :data="items" height="100%">
      <el-table-column type="expand"><template #default="{ row }"><div class="observation-detail"><RunObservation :observation="row.observation" /></div></template></el-table-column>
      <el-table-column label="运行编码" width="250" show-overflow-tooltip>
        <template #default="{ row }"><a :href="'#/runs/' + encodeURIComponent(row.runId)">{{ row.runId }}</a></template>
      </el-table-column>
      <el-table-column prop="appCode" label="应用" min-width="150" show-overflow-tooltip />
      <el-table-column label="冻结能力来源" min-width="140"><template #default="{ row }">{{ sourceText(row.observation) }}</template></el-table-column>
      <el-table-column label="关联 Trace" min-width="220" show-overflow-tooltip><template #default="{ row }">{{ traceText(row.observation) }}</template></el-table-column>
      <!-- F2-3+U16：状态列实时变色——StatusTag 双通道（6px 色点+中文），语义色复用
           tokens 的 .status 五对 token；RUNNING 态色点脉冲（reduced-motion 静止）。 -->
      <el-table-column label="状态" width="120">
        <template #default="{ row }">
          <StatusTag domain="run.status" :value="row.status" :label="row.statusLabel" />
        </template>
      </el-table-column>
      <!-- F2-3：失败行内联错误摘要列（方案 §5.6：reasonCode+首行错误；仅失败行显示）。 -->
      <el-table-column label="错误摘要" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">
          <span v-if="failureSummaries.get(row.runId)" class="error-summary">
            <code class="error-reason">{{ failureSummaries.get(row.runId)?.code }}</code>
            <span>{{ failureSummaries.get(row.runId)?.text }}</span>
          </span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <!-- U16：触发用途（trigger_type）经字典出中文，漏配兜底原值。 -->
      <el-table-column label="用途" width="100">
        <template #default="{ row }">{{ dictValue("trigger", row.triggerType) }}</template>
      </el-table-column>
      <el-table-column label="开始时间" width="180"><template #default="{ row }">{{ formatTime(row.startedAt) }}</template></el-table-column>
      <el-table-column label="结束时间" width="180"><template #default="{ row }">{{ formatTime(row.endedAt) }}</template></el-table-column>
      <el-table-column label="耗时" width="100"><template #default="{ row }">{{ durationText(row) }}</template></el-table-column>
      <template #empty>
        <EmptyState
          :variant="error ? 'error' : 'filtered'"
          :description="error ? error : '没有匹配的运行记录，请调整筛选条件'"
          :action-text="error ? '刷新重试' : '清除筛选'"
          @action="error ? load() : reset()"
        />
      </template>
    </el-table>
  </DataPage>
</template>

<style scoped>
.observation-filters { flex-basis: 100%; }
.observation-filters summary { cursor: pointer; margin-bottom: var(--sp-2); }
.advanced-fields { display: flex; flex-wrap: wrap; gap: var(--sp-3); }
.advanced-fields > * { min-width: 12rem; }
.observation-detail { padding: var(--sp-3) var(--sp-4); }
/* U16：状态列改用 shared StatusTag（色点+中文双通道），本页状态单元格样式移除。 */
/* F2-3：失败行内联错误摘要——reasonCode 用 mono 码样式，正文单行省略交给列 tooltip。 */
.error-summary { display: inline-flex; align-items: baseline; gap: var(--sp-2); min-width: 0; }
.error-reason {
  flex: none;
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--st-fail-text);
  background: color-mix(in srgb, var(--st-fail) 12%, transparent);
  border-radius: 4px;
  padding: 0 var(--sp-2);
}
@media (max-width: 600px) {
  .advanced-fields > * { min-width: 100%; }
  .observation-detail { padding: var(--sp-2); }
}
</style>
<!-- UI-04：.status 状态类此前无任何样式定义，等待确认与成功渲染无差别；
     这里做全局（非 scoped）语义色映射——RunList/RunDetail/确认中心与各资源
     列表共用 .status 类。WAITING_* 一律悬置黄，绝不与成功绿混同。 -->
<style>
.status.SUCCEEDED,
.status.PUBLISHED { color: var(--st-ok-text, #86efac); }
.status.FAILED,
.status.DISABLED { color: var(--st-fail-text, #fca5a5); }
.status.RUNNING { color: var(--st-run-text, #93c5fd); }
.status.WAITING_APPROVAL,
.status.WAITING_EXTERNAL { color: var(--st-suspend-text, #fcd34d); font-weight: 600; }
</style>
