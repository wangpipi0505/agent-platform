<script setup lang="ts">
import { computed, ref } from "vue";
import { useRouter } from "vue-router";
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
import CreateProviderDialog from "./resources/CreateProviderDialog.vue";
import ResourceDetailPanel from "./resources/ResourceDetailPanel.vue";
import { dashText, displayTime } from "./resources/resource-format";
import { useResourceList } from "./resources/useResourceList";

const router = useRouter();
usePageTitle(() => "模型供应商");
const {
  api,
  busy,
  error,
  trace,
  loadFailed,
  operation,
  success,
  filter,
  page,
  pageSize,
  filtered,
  load,
} = useResourceList("providers");

// U08（列表页规范 V2）：分页收敛 20/50/100。
pageSize.value = 20;

// U16/U08：状态筛选下拉=字典键集合生成（resource.status 通用资源状态域）。
const statusOptions = dictOptions("resource.status");

// U08 列显隐（齿轮弹层，偏好 localStorage 按页面键）与本地排序（更新于时间列）。
const columnDefs = [
  { key: "identity", label: "名称 / 编码", locked: true },
  { key: "status", label: "状态", locked: true },
  { key: "protocol", label: "协议" },
  { key: "description", label: "说明" },
  { key: "updatedAt", label: "更新于", locked: true },
  { key: "actions", label: "操作", locked: true },
];
const columnCtx = useDataPageColumns(columnDefs, "providers");
const sortableRows = computed(() =>
  filtered.value.map((row: any) => ({
    ...row,
    _updatedAt: row.updatedAt || row.createdAt || "",
  })),
);
const { sorted, onSortChange } = useLocalSort(sortableRows, "_updatedAt");
const paginated = computed(() =>
  sorted.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
);

const detail = ref<any>();
const createOpen = ref(false);
const form = ref<any>({});

function create() {
  form.value = {
    code: "",
    name: "",
    protocol: "OPENAI_COMPATIBLE",
    baseUrl: "",
    secretRef: "",
    trustLabels: [],
  };
  createOpen.value = true;
}
async function save() {
  await operation(async () => {
    if (!form.value.code?.trim()) throw new Error("请填写编码");
    await api("/admin/model-providers", "POST", form.value);
    createOpen.value = false;
    success("已保存");
    await load();
  });
}
async function testProvider(row: any) {
  await operation(async () => {
    detail.value = await api(`/admin/model-providers/${row.id}/test`, "POST");
    success("连接测试已返回");
  });
}

// —— U08 已生效筛选 chips 回显 + 一键清空 ——
const hasFilter = computed(() => Boolean(filter.keyword || filter.status));
const chips = computed(() => {
  const list: { key: string; label: string; clear: () => void }[] = [];
  if (filter.keyword)
    list.push({ key: "keyword", label: `搜索：${filter.keyword}`, clear: () => (filter.keyword = "") });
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

// U08 行操作收纳：模型条目平铺，测试连接/查看详情收进「⋯」。
function onRowCommand(command: string, row: any) {
  if (command === "test") void testProvider(row);
  else if (command === "detail") detail.value = row;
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
        title="模型供应商"
        subtitle="登记模型端点、凭据引用与数据分类。"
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
        placeholder="搜索供应商名称或编码"
        style="width: 16rem"
      />
      <el-select
        v-model="filter.status"
        clearable
        placeholder="状态"
        aria-label="供应商状态筛选"
        style="width: 10rem"
      >
        <el-option
          v-for="option in statusOptions"
          :key="option.value"
          :value="option.value"
          :label="option.label"
        />
      </el-select>
      <div class="list-toolbar">
        <el-button type="primary" v-permission="'admin'" @click="create()"
          >添加供应商</el-button
        >
      </div>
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
      <el-table-column v-if="columnCtx.colVisible('identity')" label="名称 / 编码" width="200" class-name="resource-identity-column">
        <template #default="{ row }">
          <strong class="resource-identity" :title="row.name">{{ row.name }}</strong>
          <div class="muted resource-identity" :title="row.code">
            {{ row.code }}
            <!-- AP-S06：fixture 演示数据带可区分标识，不与“可用”状态混同。 -->
            <el-tag
              v-if="row.source === 'FIXTURE'"
              size="small"
              type="warning"
              effect="plain"
              >内置</el-tag
            >
          </div>
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('status')" label="状态" width="100">
        <template #default="{ row }">
          <StatusTag domain="resource.status" :value="row.status" :label="row.statusLabel" />
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('protocol')" label="协议" width="120">
        <template #default="{ row }">{{ dashText(row.protocol) }}</template>
      </el-table-column>
      <el-table-column
        v-if="columnCtx.colVisible('description')"
        prop="description"
        label="说明"
        min-width="180"
        show-overflow-tooltip
      />
      <el-table-column
        v-if="columnCtx.colVisible('updatedAt')"
        label="更新于"
        width="160"
        sortable="custom"
        prop="_updatedAt"
      >
        <template #default="{ row }">
          <span :title="row._updatedAt || undefined">{{ displayTime(row._updatedAt) }}</span>
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('actions')" label="操作" fixed="right" width="140">
        <template #default="{ row }">
          <div class="table-row-actions">
            <el-button
              text
              @click="router.push(`/model/management?provider=${row.id}`)"
              >模型条目</el-button
            >
            <!-- U08：行操作 ≤2 平铺，其余收「⋯」下拉（测试连接/查看详情）。 -->
            <el-dropdown trigger="click" @command="(command: string) => onRowCommand(command, row)">
              <el-button text class="table-row-more" aria-label="更多操作">⋯</el-button>
              <template #dropdown>
                <el-dropdown-item command="test" v-permission="'admin'">测试连接</el-dropdown-item>
                <el-dropdown-item command="detail">查看详情</el-dropdown-item>
              </template>
            </el-dropdown>
          </div>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState
          :variant="loadFailed ? 'error' : hasFilter ? 'filtered' : 'create'"
          :description="loadFailed ? '供应商列表暂不可用' : ''"
          :action-text="loadFailed ? '刷新重试' : hasFilter ? '清空筛选' : '添加供应商'"
          @action="loadFailed ? load() : hasFilter ? clearFilters() : create()"
        />
      </template>
    </el-table>
  </DataPage>
  <ResourceDetailPanel :detail="detail" />
  <CreateProviderDialog
    v-model="createOpen"
    :form="form"
    :busy="busy"
    @save="save"
  />
</template>

<style scoped>
/* U08：行操作「⋯」更多按钮（视觉与平铺按钮对齐） */
.table-row-more {
  font-weight: 700;
  letter-spacing: 2px;
}
</style>
