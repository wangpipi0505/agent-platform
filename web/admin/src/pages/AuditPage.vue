<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import PageHeader from "../PageHeader.vue";
import { usePageTitle } from "../usePageOperation";
import DataPage from "../../../shared/components/DataPage.vue";
import EmptyState from "../../../shared/components/EmptyState.vue";
import ErrorBanner from "../../../shared/components/ErrorBanner.vue";
import TableSkeleton from "../../../shared/components/TableSkeleton.vue";
import CodeViewer from "../../../shared/CodeViewer.vue";
import { dictOptions, dictValue } from "../../../shared/dict";
import { useDataPageColumns } from "../../../shared/hooks/useDataPageColumns";
import { useLocalSort } from "../../../shared/hooks/useLocalSort";
import { dashText, displayTime } from "./resources/resource-format";
import { useResourceList } from "./resources/useResourceList";
import {
  AUDIT_EXPORT_LIMIT,
  AUDIT_TIME_RANGES,
  EMPTY_AUDIT_FILTER,
  auditPrincipals,
  buildAuditCsv,
  filterAuditRows,
  hasAuditFilter,
  type AuditFilter,
  type AuditRow,
} from "./audit-query";

usePageTitle(() => "审计记录");
// U16：审计事件类型列与筛选下拉全部经 shared/dict 的 audit.type 域（选项=字典键集合生成）。
const auditTypeOptions = dictOptions("audit.type");
const { busy, error, trace, loadFailed, items, load } = useResourceList("audit");

// U08（列表页规范 V2）：分页收敛 20/50/100。
const pageSize = ref(20);
const page = ref(1);

// —— U15 结构化查询：时间范围（1h/24h/7d 快捷）+ 操作者 + 事件类型 + 关键词 ——
// 数据源仍是 /admin/audit 投影（≤500 行窗口），过滤纯前端（audit-query.ts 纯函数层）。
const auditFilter = reactive<AuditFilter>({ ...EMPTY_AUDIT_FILTER });
const filtered = computed(() => filterAuditRows(items.value, auditFilter));
const principalOptions = computed(() => auditPrincipals(items.value));
watch(auditFilter, () => {
  page.value = 1;
});

// U08 列显隐与本地排序（发生时间列 + 序号计数列）。
const columnDefs = [
  { key: "runId", label: "运行编码", locked: true },
  { key: "type", label: "事件", locked: true },
  { key: "principalId", label: "操作者" },
  { key: "seq", label: "序号" },
  { key: "createdAt", label: "发生时间", locked: true },
  { key: "actions", label: "操作", locked: true },
];
const columnCtx = useDataPageColumns(columnDefs, "audit");
const { sorted, onSortChange } = useLocalSort(filtered, "createdAt");
const paginated = computed(() =>
  sorted.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
);

// —— U15 已生效筛选 chips 回显 + 一键清空 ——
const hasFilter = computed(() => hasAuditFilter(auditFilter));
const chips = computed(() => {
  const list: { key: string; label: string; clear: () => void }[] = [];
  if (auditFilter.range) {
    const label =
      AUDIT_TIME_RANGES.find((option) => option.value === auditFilter.range)?.label ??
      auditFilter.range;
    list.push({ key: "range", label: `时间：${label}`, clear: () => (auditFilter.range = "") });
  }
  if (auditFilter.principal)
    list.push({
      key: "principal",
      label: `操作者：${auditFilter.principal}`,
      clear: () => (auditFilter.principal = ""),
    });
  if (auditFilter.type)
    list.push({
      key: "type",
      label: `事件：${dictValue("audit.type", auditFilter.type)}`,
      clear: () => (auditFilter.type = ""),
    });
  if (auditFilter.keyword.trim())
    list.push({
      key: "keyword",
      label: `关键词：${auditFilter.keyword.trim()}`,
      clear: () => (auditFilter.keyword = ""),
    });
  return list;
});
function clearFilters() {
  Object.assign(auditFilter, EMPTY_AUDIT_FILTER);
}

// —— U15 详情抽屉：单条审计的上下文 JSON 只读 CodeViewer ——
const drawerOpen = ref(false);
const detail = ref<AuditRow | null>(null);
function openDetail(row: AuditRow) {
  detail.value = row;
  drawerOpen.value = true;
}
function pretty(value: unknown): string {
  if (value === null || value === undefined || value === "") return "";
  if (typeof value !== "string") return JSON.stringify(value, null, 2);
  try {
    return JSON.stringify(JSON.parse(value), null, 2);
  } catch {
    return value;
  }
}
const detailPayload = computed(() => pretty(detail.value?.payload));
const detailTypeLabel = computed(() => dictValue("audit.type", detail.value?.type));

// —— U15 导出 CSV：当前筛选结果，前端生成；超 5000 行提示分批 ——
function exportCsv() {
  const rows = sorted.value;
  if (!rows.length) {
    ElMessage.info("当前筛选没有可导出的审计记录");
    return;
  }
  if (rows.length > AUDIT_EXPORT_LIMIT) {
    ElMessage.warning(
      `当前筛选 ${rows.length} 行超过单批 ${AUDIT_EXPORT_LIMIT} 行上限，请缩小时间范围后分批导出`,
    );
    return;
  }
  const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, "-");
  const blob = new Blob([buildAuditCsv(rows, (value) => dictValue("audit.type", value))], {
    type: "text/csv;charset=utf-8",
  });
  const url = URL.createObjectURL(blob);
  const link = document.createElement("a");
  link.href = url;
  link.download = `audit-${stamp}.csv`;
  link.click();
  URL.revokeObjectURL(url);
  ElMessage.success(`已导出 ${rows.length} 行审计记录`);
}
</script>

<template>
  <DataPage
    v-model:page="page"
    v-model:page-size="pageSize"
    :total="filtered.length"
    :column-ctx="columnCtx"
  >
    <template #header>
      <PageHeader
        title="审计记录"
        subtitle="按时间范围、操作者与事件类型追踪运行事件；支持详情抽屉与 CSV 导出。"
        :busy="busy"
        @refresh="load"
      >
        <template #actions>
          <el-button :disabled="!sorted.length" @click="exportCsv">导出 CSV</el-button>
        </template>
      </PageHeader>
    </template>
    <template #error>
      <ErrorBanner :error="error" :trace="trace" />
    </template>
    <template #filters>
      <!-- U15-02：时间范围（快捷 1h/24h/7d）+操作者+事件类型三条件组合查询。 -->
      <el-select
        v-model="auditFilter.range"
        aria-label="时间范围"
        style="width: 10.5rem"
      >
        <el-option
          v-for="option in AUDIT_TIME_RANGES"
          :key="option.value"
          :value="option.value"
          :label="option.label"
        />
      </el-select>
      <el-select
        v-model="auditFilter.principal"
        filterable
        clearable
        placeholder="操作者"
        aria-label="操作者筛选"
        style="width: 12rem"
      >
        <el-option
          v-for="principal in principalOptions"
          :key="principal"
          :value="principal"
          :label="principal"
        />
      </el-select>
      <!-- U16：事件类型筛选=字典键集合生成的下拉（audit.type 域，全中文选项）。 -->
      <el-select
        v-model="auditFilter.type"
        clearable
        placeholder="事件类型"
        aria-label="审计事件类型筛选"
        style="width: 12rem"
      >
        <el-option
          v-for="option in auditTypeOptions"
          :key="option.value"
          :value="option.value"
          :label="option.label"
        />
      </el-select>
      <el-input
        v-model="auditFilter.keyword"
        clearable
        placeholder="搜索运行编码或上下文关键词"
        style="width: 16rem"
      />
    </template>
    <template #chips>
      <el-tag
        v-for="chip in chips"
        :key="chip.key"
        closable
        @close="chip.clear()"
        >{{ chip.label }}</el-tag
      >
      <el-button v-if="hasFilter" text size="small" @click="clearFilters"
        >清空全部</el-button
      >
    </template>
    <TableSkeleton v-if="busy" />
    <el-table v-else :data="paginated" stripe height="100%" @sort-change="onSortChange">
      <el-table-column v-if="columnCtx.colVisible('runId')" label="运行编码" min-width="260">
        <template #default="{ row }">
          <a :href="'#/runs/' + encodeURIComponent(row.runId)">{{
            row.runId
          }}</a>
        </template>
      </el-table-column>
      <!-- U16：事件类型经字典出中文（漏配兜底显示原值），原码以 title 悬浮保留供追溯。 -->
      <el-table-column v-if="columnCtx.colVisible('type')" label="事件" width="170">
        <template #default="{ row }">
          <span :title="row.type">{{ dictValue("audit.type", row.type) }}</span>
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('principalId')" label="操作者" width="130">
        <template #default="{ row }">{{ dashText(row.principalId) }}</template>
      </el-table-column>
      <el-table-column
        v-if="columnCtx.colVisible('seq')"
        label="序号"
        width="80"
        sortable="custom"
        prop="seq"
        class-name="tabular-nums"
      >
        <template #default="{ row }">{{ row.seq ?? "—" }}</template>
      </el-table-column>
      <el-table-column
        v-if="columnCtx.colVisible('createdAt')"
        label="发生时间"
        width="160"
        sortable="custom"
        prop="createdAt"
      >
        <template #default="{ row }">
          <span :title="row.createdAt || undefined">{{ displayTime(row.createdAt) }}</span>
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('actions')" label="操作" fixed="right" width="110">
        <template #default="{ row }">
          <el-button text @click="openDetail(row)">查看详情</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState
          :variant="loadFailed ? 'error' : hasFilter ? 'filtered' : 'create'"
          :description="loadFailed ? '审计记录暂不可用' : ''"
          :action-text="loadFailed ? '刷新重试' : hasFilter ? '清空筛选' : ''"
          @action="loadFailed ? load() : clearFilters()"
        />
      </template>
    </el-table>
  </DataPage>
  <!-- U15-02：详情抽屉——概要字段 + 上下文 JSON 只读 CodeViewer（请求/响应事实在载荷内）。 -->
  <el-drawer
    v-model="drawerOpen"
    :title="detail ? `审计详情 · ${detailTypeLabel}` : '审计详情'"
    size="42rem"
    destroy-on-close
  >
    <template v-if="detail">
      <el-descriptions :column="1" border size="small" class="audit-detail-meta">
        <el-descriptions-item label="运行编码">
          <span class="mono">{{ detail.runId || "—" }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="事件">
          {{ detailTypeLabel }}
          <span v-if="detail.type" class="muted mono">（{{ detail.type }}）</span>
        </el-descriptions-item>
        <el-descriptions-item label="操作者">{{ dashText(detail.principalId) }}</el-descriptions-item>
        <el-descriptions-item label="序号">{{ detail.seq ?? "—" }}</el-descriptions-item>
        <el-descriptions-item label="发生时间">
          <span :title="detail.createdAt || undefined">{{ displayTime(detail.createdAt) }}</span>
        </el-descriptions-item>
      </el-descriptions>
      <template v-if="detailPayload">
        <h3 class="audit-detail-heading">上下文 JSON（只读）</h3>
        <CodeViewer :content="detailPayload" />
      </template>
      <EmptyState
        v-else
        variant="create"
        description="该记录没有上下文载荷"
        action-text=""
      />
    </template>
  </el-drawer>
</template>

<style scoped>
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 0.85rem;
  overflow-wrap: anywhere;
}
.muted {
  color: var(--el-text-color-secondary);
}
.audit-detail-meta {
  margin-bottom: 1rem;
}
.audit-detail-heading {
  margin: 0 0 0.5rem;
  font-size: 0.95rem;
}
</style>
