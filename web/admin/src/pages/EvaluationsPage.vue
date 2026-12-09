<script setup lang="ts">
import { computed, ref } from "vue";
import PageHeader from "../PageHeader.vue";
import { usePageTitle } from "../usePageOperation";
import DataPage from "../../../shared/components/DataPage.vue";
import EmptyState from "../../../shared/components/EmptyState.vue";
import ErrorBanner from "../../../shared/components/ErrorBanner.vue";
import StatusTag from "../../../shared/components/StatusTag.vue";
import TableSkeleton from "../../../shared/components/TableSkeleton.vue";
import { dictOptions } from "../../../shared/dict";
import { useDataPageColumns } from "../../../shared/hooks/useDataPageColumns";
import { useLocalSort } from "../../../shared/hooks/useLocalSort";
import ResourceDetailPanel from "./resources/ResourceDetailPanel.vue";
import { displayTime, evalPassText } from "./resources/resource-format";
import { useResourceList } from "./resources/useResourceList";

usePageTitle(() => "评测中心");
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
} = useResourceList("evaluations");

// U08（列表页规范 V2）：分页收敛 20/50/100。
pageSize.value = 20;

// U16/U08：评测状态筛选下拉=字典键集合生成（report.status 域）。
const statusOptions = dictOptions("report.status");

// U08 列显隐与本地排序（评测时间时间列 + 通过用例计数列）。
const columnDefs = [
  { key: "appCode", label: "应用", locked: true },
  { key: "draftRev", label: "草稿版本" },
  { key: "pass", label: "通过用例" },
  { key: "status", label: "状态", locked: true },
  { key: "createdAt", label: "评测时间", locked: true },
  { key: "actions", label: "操作", locked: true },
];
const columnCtx = useDataPageColumns(columnDefs, "evaluations");
const sortableRows = computed(() =>
  filtered.value.map((row: any) => {
    const results = Array.isArray(row.results) ? row.results : [];
    return {
      ...row,
      _passRatio: results.length ? results.filter((item: any) => item.passed).length / results.length : -1,
    };
  }),
);
const { sorted, onSortChange } = useLocalSort(sortableRows, "createdAt");
const paginated = computed(() =>
  sorted.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
);

const detail = ref<any>();

// —— U08 已生效筛选 chips 回显 + 一键清空 ——
const hasFilter = computed(() => Boolean(filter.keyword || filter.status));
const chips = computed(() => {
  const list: { key: string; label: string; clear: () => void }[] = [];
  if (filter.keyword)
    list.push({ key: "keyword", label: `应用编码：${filter.keyword}`, clear: () => (filter.keyword = "") });
  if (filter.status)
    list.push({
      key: "status",
      label: `状态：${statusOptions.find((option) => option.value === filter.status)?.label || filter.status}`,
      clear: () => (filter.status = ""),
    });
  return list;
});
function clearFilters() {
  filter.keyword = "";
  filter.status = "";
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
        title="评测中心"
        subtitle="查看候选评测结果与门禁结论。"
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
        placeholder="搜索应用编码"
        style="width: 16rem"
      />
      <el-select
        v-model="filter.status"
        clearable
        placeholder="状态"
        aria-label="评测状态筛选"
        style="width: 12rem"
      >
        <el-option
          v-for="option in statusOptions"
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
      <el-table-column v-if="columnCtx.colVisible('appCode')" label="应用" min-width="220">
        <template #default="{ row }">
          <a :href="'#/apps/' + encodeURIComponent(row.appCode)">{{
            row.appCode
          }}</a>
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('draftRev')" label="草稿版本" width="100" class-name="tabular-nums">
        <template #default="{ row }">{{
          row.draftRev ? "v" + row.draftRev : "—"
        }}</template>
      </el-table-column>
      <el-table-column
        v-if="columnCtx.colVisible('pass')"
        label="通过用例"
        width="100"
        sortable="custom"
        prop="_passRatio"
        class-name="tabular-nums"
      >
        <template #default="{ row }">{{ evalPassText(row) }}</template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('status')" label="状态" width="110">
        <template #default="{ row }">
          <StatusTag domain="report.status" :value="row.status" :label="row.statusLabel" />
        </template>
      </el-table-column>
      <el-table-column
        v-if="columnCtx.colVisible('createdAt')"
        label="评测时间"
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
          <div class="table-row-actions">
            <el-button text @click="detail = row">查看详情</el-button>
          </div>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState
          :variant="loadFailed ? 'error' : hasFilter ? 'filtered' : 'create'"
          :description="loadFailed ? '评测记录暂不可用' : ''"
          :action-text="loadFailed ? '刷新重试' : hasFilter ? '清空筛选' : ''"
          @action="loadFailed ? load() : clearFilters()"
        />
      </template>
    </el-table>
  </DataPage>
  <ResourceDetailPanel :detail="detail" />
</template>
