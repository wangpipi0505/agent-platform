<script setup lang="ts">
import { computed, nextTick, ref } from "vue";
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
import CreatePromptTemplateDialog from "./resources/CreatePromptTemplateDialog.vue";
import ResourceDetail from "../ResourceDetail.vue";
import { preparePromptTemplate, type PromptTemplateForm } from "./resources/prompt-template-form";
import { displayTime } from "./resources/resource-format";
import { useResourceList } from "./resources/useResourceList";

usePageTitle(() => "提示词模板");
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
} = useResourceList("templates");

// U08（列表页规范 V2）：分页收敛 20/50/100。
pageSize.value = 20;

// U16/U08：状态筛选下拉=字典键集合生成（resource.status 通用资源状态域）。
const statusOptions = dictOptions("resource.status");

// U08 列显隐与本地排序（更新于时间列 + 变量计数列）。
const columnDefs = [
  { key: "identity", label: "名称 / 编码", locked: true },
  { key: "status", label: "状态", locked: true },
  { key: "variables", label: "变量" },
  { key: "content", label: "模板内容" },
  { key: "updatedAt", label: "更新于", locked: true },
  { key: "actions", label: "操作", locked: true },
];
const columnCtx = useDataPageColumns(columnDefs, "prompt-templates");
const sortableRows = computed(() =>
  filtered.value.map((row: any) => ({
    ...row,
    _updatedAt: row.updatedAt || row.createdAt || "",
    _variableCount: Array.isArray(row.variables) ? row.variables.length : -1,
  })),
);
const { sorted, onSortChange } = useLocalSort(sortableRows, "_updatedAt");
const paginated = computed(() =>
  sorted.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
);

type TemplateSummary = Pick<PromptTemplateForm, "code" | "name"> & { description?: string };
const detail = ref<TemplateSummary>();
const detailSection = ref<HTMLElement>();
async function openDetail(row: TemplateSummary) {
  detail.value = row;
  await nextTick();
  detailSection.value?.scrollIntoView({ block: "nearest" });
}
const createOpen = ref(false);
const form = ref<PromptTemplateForm>({ code: "", name: "", content: "", variables: [] });

function create() {
  form.value = { code: "", name: "", content: "", variables: [] };
  createOpen.value = true;
}
async function save() {
  await operation(async () => {
    const draft = preparePromptTemplate(form.value);
    await api("/admin/prompt-templates", "POST", draft);
    createOpen.value = false;
    success("已保存草稿");
    await load();
    await openDetail({ code: draft.code, name: draft.name });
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
        title="提示词模板"
        subtitle="沉淀可复用的提示词与变量声明。"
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
        placeholder="搜索模板名称或编码"
        style="width: 16rem"
      />
      <el-select
        v-model="filter.status"
        clearable
        placeholder="状态"
        aria-label="模板状态筛选"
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
        <el-button type="primary" v-permission="'edit'" @click="create()"
          >创建提示词模板</el-button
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
          <strong class="resource-identity" :title="row.name || row.code">{{ row.name || row.code }}</strong>
          <div class="muted resource-identity" :title="row.code">{{ row.code }}</div>
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('status')" label="状态" width="100">
        <template #default="{ row }">
          <StatusTag domain="resource.status" :value="row.status" :label="row.statusLabel" />
        </template>
      </el-table-column>
      <el-table-column
        v-if="columnCtx.colVisible('variables')"
        label="变量"
        width="90"
        sortable="custom"
        prop="_variableCount"
        class-name="tabular-nums"
      >
        <template #default="{ row }">{{
          Array.isArray(row.variables) ? row.variables.length : "—"
        }}</template>
      </el-table-column>
      <el-table-column
        v-if="columnCtx.colVisible('content')"
        prop="content"
        label="模板内容"
        min-width="260"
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
            <el-button text @click="openDetail(row)">查看详情</el-button>
          </div>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState
          :variant="loadFailed ? 'error' : hasFilter ? 'filtered' : 'create'"
          :description="loadFailed ? '模板列表暂不可用' : ''"
          :action-text="loadFailed ? '刷新重试' : hasFilter ? '清空筛选' : '创建提示词模板'"
          @action="loadFailed ? load() : hasFilter ? clearFilters() : create()"
        />
      </template>
    </el-table>
  </DataPage>
  <section v-if="detail" ref="detailSection" aria-label="提示词模板详情">
    <ResourceDetail :key="detail.code" :resource="detail" kind="template" />
  </section>
  <CreatePromptTemplateDialog
    v-model="createOpen"
    :form="form"
    :busy="busy"
    @save="save"
  />
</template>
