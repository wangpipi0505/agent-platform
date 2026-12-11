<script setup lang="ts">
import { rememberSelfCheck } from "../model-self-check-receipt";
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
import CreateModelEntryDialog from "./resources/CreateModelEntryDialog.vue";
import ResourceDetailPanel from "./resources/ResourceDetailPanel.vue";
import { dashText, displayTime } from "./resources/resource-format";
import { useResourceList } from "./resources/useResourceList";

usePageTitle(() => "模型条目");
const {
  auth,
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
  providerId,
  filtered,
  load,
} = useResourceList("entries", { providerScoped: true });

// U08（列表页规范 V2）：分页收敛 20/50/100。
pageSize.value = 20;

// U16/U08：状态筛选下拉=字典键集合生成（resource.status 通用资源状态域）。
const statusOptions = dictOptions("resource.status");

// U08 列显隐与本地排序（更新于时间列）。
const columnDefs = [
  { key: "identity", label: "名称 / 模型", locked: true },
  { key: "status", label: "状态", locked: true },
  { key: "providerId", label: "供应商" },
  { key: "capabilities", label: "能力" },
  { key: "updatedAt", label: "更新于", locked: true },
  { key: "actions", label: "操作", locked: true },
];
const columnCtx = useDataPageColumns(columnDefs, "model-entries");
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
const providers = ref<any[]>([]);
const demoMode = typeof import.meta.env.VITE_MOCK === "string" && import.meta.env.VITE_MOCK !== "false";

async function create() {
  await operation(async () => {
    providers.value = await api<any[]>("/admin/model-providers");
    form.value = {
      providerId: providerId.value ? (demoMode ? providers.value.find(provider => String(provider.id) === providerId.value)?.id ?? providerId.value : Number(providerId.value)) : null,
      modelName: "",
      displayName: "",
      contextWindow: 8192,
      maxOutputTokens: 2048,
      capabilities: ["chat"],
      tokenizerUrl: "",
    };
    createOpen.value = true;
  });
}
async function save() {
  await operation(async () => {
    if (demoMode && !providers.value.some(provider => String(provider.id) === String(form.value.providerId)))
      throw new Error("请选择已登记的供应商");
    for (const key of demoMode ? ["contextWindow", "maxOutputTokens"] : ["providerId", "contextWindow", "maxOutputTokens"]) {
      form.value[key] = Number(form.value[key]);
      if (!Number.isFinite(form.value[key]) || form.value[key] <= 0)
        throw new Error(`${key} 必须是正数`);
    }
    if (!form.value.modelName?.trim()) throw new Error("请填写模型调用名称");
    await api("/admin/model-entries", "POST", form.value);
    createOpen.value = false;
    success("已保存");
    await load();
  });
}
async function testEntry(row: any) {
  await operation(async () => {
    const result = await api<any>(`/admin/model-entries/${row.id}/test`, "POST");
    rememberSelfCheck(auth, row.id, result);
    if (!result?.ok)
      throw new Error(
        [result?.stage, result?.reason].filter(Boolean).join("：") ||
          "模型条目自检未通过",
      );
    const checks = (result.checks || []) as any[];
    const passed = checks.filter((check) => check.status === "PASS").length;
    success(
      `自检通过：${result.model || "模型"}，${result.latencyMs}ms，${passed}/${checks.length} 项检查通过`,
    );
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
        title="模型条目"
        subtitle="绑定供应商模型、能力、上下文与 Token 计数方式。"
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
        placeholder="搜索模型名称或编码"
        style="width: 16rem"
      />
      <el-select
        v-model="filter.status"
        clearable
        placeholder="状态"
        aria-label="模型条目状态筛选"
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
          >添加模型条目</el-button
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
      <el-table-column v-if="columnCtx.colVisible('identity')" label="名称 / 模型" width="210" class-name="resource-identity-column">
        <template #default="{ row }">
          <strong class="resource-identity" :title="row.displayName || row.modelName">{{ row.displayName || row.modelName }}</strong>
          <div class="muted resource-identity" :title="row.modelName">
            {{ row.modelName }}
            <!-- AP-S06：fixture 供应商名下的条目随供应商带来源标识。 -->
            <el-tag
              v-if="row.provider && row.provider.source === 'FIXTURE'"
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
      <el-table-column v-if="columnCtx.colVisible('providerId')" label="供应商" width="110" class-name="tabular-nums">
        <template #default="{ row }">{{ dashText(row.provider?.name || row.providerId) }}</template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('capabilities')" label="能力" min-width="160">
        <template #default="{ row }">{{
          Array.isArray(row.capabilities) ? row.capabilities.join(", ") : "—"
        }}</template>
      </el-table-column>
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
      <el-table-column v-if="columnCtx.colVisible('actions')" label="操作" fixed="right" width="180">
        <template #default="{ row }">
          <div class="table-row-actions">
            <el-button text v-permission="'admin'" @click="testEntry(row)"
              >自检</el-button
            >
            <el-button text @click="detail = row">查看详情</el-button>
          </div>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState
          :variant="loadFailed ? 'error' : hasFilter ? 'filtered' : 'create'"
          :description="loadFailed ? '模型条目列表暂不可用' : ''"
          :action-text="loadFailed ? '刷新重试' : hasFilter ? '清空筛选' : '添加模型条目'"
          @action="loadFailed ? load() : hasFilter ? clearFilters() : create()"
        />
      </template>
    </el-table>
  </DataPage>
  <ResourceDetailPanel :detail="detail" />
  <CreateModelEntryDialog
    v-model="createOpen"
    :form="form"
    :providers="providers"
    :busy="busy"
    @save="save"
  />
</template>
