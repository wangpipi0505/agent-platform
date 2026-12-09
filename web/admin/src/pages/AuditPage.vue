<script setup lang="ts">
import { computed, ref } from "vue";
import PageHeader from "../PageHeader.vue";
import { usePageTitle } from "../usePageOperation";
import DataPage from "../../../shared/components/DataPage.vue";
import EmptyState from "../../../shared/components/EmptyState.vue";
import ErrorBanner from "../../../shared/components/ErrorBanner.vue";
import TableSkeleton from "../../../shared/components/TableSkeleton.vue";
import { dictOptions, dictValue } from "../../../shared/dict";
import { useDataPageColumns } from "../../../shared/hooks/useDataPageColumns";
import { useLocalSort } from "../../../shared/hooks/useLocalSort";
import ResourceDetailPanel from "./resources/ResourceDetailPanel.vue";
import { dashText, displayTime } from "./resources/resource-format";
import { useResourceList } from "./resources/useResourceList";

usePageTitle(() => "审计记录");
// U16：审计事件类型列与筛选下拉全部经 shared/dict 的 audit.type 域（选项=字典键集合生成）。
const auditTypeOptions = dictOptions("audit.type");
const {
  busy,
  error,
  trace,
  loadFailed,
  filter,
  page,
  pageSize,
  filtered,
  load,
} = useResourceList("audit");

// U08（列表页规范 V2）：分页收敛 20/50/100。
pageSize.value = 20;

// U08 列显隐与本地排序（发生时间时间列 + 序号计数列）。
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

const detail = ref<any>();

// —— U08 已生效筛选 chips 回显 + 一键清空 ——
const hasFilter = computed(() => Boolean(filter.keyword || filter.type));
const chips = computed(() => {
  const list: { key: string; label: string; clear: () => void }[] = [];
  if (filter.keyword)
    list.push({ key: "keyword", label: `运行编码：${filter.keyword}`, clear: () => (filter.keyword = "") });
  if (filter.type)
    list.push({ key: "type", label: `事件：${dictValue("audit.type", filter.type)}`, clear: () => (filter.type = "") });
  return list;
});
function clearFilters() {
  filter.keyword = "";
  filter.type = "";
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
        subtitle="按运行追踪事件、操作者与发生时间。"
        :busy="busy"
        @refresh="load"
      />
    </template>
    <template #error>
      <ErrorBanner :error="error" :trace="trace" />
    </template>
    <template #filters>
      <el-input
        v-model="filter.keyword"
        clearable
        placeholder="搜索运行编码"
        style="width: 16rem"
      />
      <!-- U16：事件类型筛选=字典键集合生成的下拉（audit.type 域，全中文选项）。 -->
      <el-select
        v-model="filter.type"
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
          <el-button text @click="detail = row">查看详情</el-button>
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
  <ResourceDetailPanel :detail="detail" />
</template>
