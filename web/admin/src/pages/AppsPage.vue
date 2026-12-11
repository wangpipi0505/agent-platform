<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { RouterLink, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import {
  copyApplicationBody,
} from "../../../shared/statistics-lifecycle";
import BusinessCategorySelect from "../BusinessCategorySelect.vue";
import PageHeader from "../PageHeader.vue";
import { usePageTitle } from "../usePageOperation";
import DataPage from "../../../shared/components/DataPage.vue";
import EmptyState from "../../../shared/components/EmptyState.vue";
import ErrorBanner from "../../../shared/components/ErrorBanner.vue";
import StatusTag from "../../../shared/components/StatusTag.vue";
import TableSkeleton from "../../../shared/components/TableSkeleton.vue";
import { dictOptions, dictValue } from "../../../shared/dict";
import { useDataPageColumns } from "../../../shared/hooks/useDataPageColumns";
import { useLocalSort } from "../../../shared/hooks/useLocalSort";
import CopyApplicationDialog from "./resources/CopyApplicationDialog.vue";
import CreateApplicationDialog from "./resources/CreateApplicationDialog.vue";
import QuickBuildWizard from "./quick-build/QuickBuildWizard.vue";
import ResourceDetailPanel from "./resources/ResourceDetailPanel.vue";
import { dashText, displayTime } from "./resources/resource-format";
import { useResourceList } from "./resources/useResourceList";

const router = useRouter();
usePageTitle(() => "智能体管理");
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
  filtered,
  load,
} = useResourceList("apps", { serverFiltered: true });

// U08（列表页规范 V2）：分页收敛 20/50/100（DataPage 钉底+跳页+共 N 条）
pageSize.value = 20;

// U16：状态筛选下拉由字典键集合生成（app.status 域，全站唯一映射点）。
const statusOptions = dictOptions("app.status");

// U08 列显隐：登记列清单（齿轮弹层），偏好存 localStorage 按页面键；关键列锁定。
const columnDefs = [
  { key: "identity", label: "名称 / 编码", locked: true },
  { key: "status", label: "状态", locked: true },
  { key: "version", label: "当前版本" },
  { key: "effective", label: "目标环境 / 最近生效" },
  { key: "type", label: "类型" },
  { key: "domain", label: "专业领域" },
  { key: "bizCategory", label: "业务分类" },
  { key: "description", label: "说明" },
  { key: "updatedAt", label: "更新于", locked: true },
  { key: "actions", label: "操作", locked: true },
];
const columnCtx = useDataPageColumns(columnDefs, "apps");

// U08 本地排序：更新于时间列 + 当前版本计数列（sortable="custom"，前端排）。
const sortableRows = computed(() =>
  filtered.value.map((row: any) => ({
    ...row,
    _updatedAt: row.updatedAt || row.startedAt || row.createdAt || "",
  })),
);
const { sorted, onSortChange } = useLocalSort(sortableRows, "_updatedAt");
const paginated = computed(() =>
  sorted.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
);

const detail = ref<any>();
const createOpen = ref(false);
const form = ref<any>({});
const copySource = ref("");
const copyForm = ref({ code: "", name: "" });
const copyError = ref("");
const copying = ref(false);
const templateSelectionEnabled = import.meta.env.VITE_PROMPT_TEMPLATE_SELECTION !== "false";
// U04 一站式快速构建向导：入口与「创建智能体」并列（权限同创建）。
const quickBuildOpen = ref(false);

function create() {
  form.value = {
    code: "",
    name: "",
    type: "CHAT",
    description: "",
    domain: "",
    bizCategory: "",
    tags: [],
    promptMode: templateSelectionEnabled ? "TEMPLATE" : "INLINE",
    promptTemplateRef: { code: "", version: undefined },
  };
  createOpen.value = true;
}

function onQuickBuildFinished(appCode: string) {
  if (appCode) void router.push(`/apps/${encodeURIComponent(appCode)}/orchestration/publish`);
}

async function save() {
  await operation(async () => {
    if (!form.value.name?.trim()) throw new Error("请填写智能体名称");
    if (!form.value.code?.trim()) throw new Error("请填写编码");
    const { promptMode, promptTemplateRef, ...body } = form.value;
    if (promptMode === "TEMPLATE") {
      if (!promptTemplateRef?.code || !Number.isInteger(promptTemplateRef.version))
        throw new Error("请选择已发布的模板和精确版本");
      body.promptTemplateRef = { code: promptTemplateRef.code, version: promptTemplateRef.version };
    }
    const saved = await api<{ code: string }>("/admin/apps", "POST", body);
    createOpen.value = false;
    success("已保存");
    await router.push('/apps/' + encodeURIComponent(saved.code) + '/orchestration/publish');
  });
}

function startCopy(row: any) {
  copySource.value = row.code;
  copyForm.value = { code: "", name: `${row.name} 副本` };
  copyError.value = "";
}
async function copyApplication() {
  if (copying.value || !auth.can("edit")) return;
  copyError.value = "";
  let body: { code: string; name: string };
  try {
    body = copyApplicationBody(copyForm.value);
  } catch (e: any) {
    copyError.value = e.message;
    return;
  }
  copying.value = true;
  try {
    const result = await api<any>(
      `/admin/apps/${encodeURIComponent(copySource.value)}/copy`,
      "POST",
      body,
    );
    copySource.value = "";
    void router.push(`/apps/${encodeURIComponent(result.code)}`);
  } catch (e: any) {
    copyError.value =
      e.status === 403 ? "当前账号没有复制智能体的权限" : e.message;
  } finally {
    copying.value = false;
  }
}

// U08 行操作收纳：≤2 个平铺（运行 + 更多），复制/查看详情收进「⋯」下拉。
async function copyCode(code: string) {
  try {
    await navigator.clipboard.writeText(code);
    ElMessage.success("已复制应用编码");
  } catch {
    ElMessage.info("请选中名称下方的编码复制");
  }
}

function primaryAction(row: any) {
  const path = "/apps/" + encodeURIComponent(row.code);
  if (row.publishBlocked) return { label: "处理问题", path: path + "/orchestration/publish" };
  if (["DISABLED", "ARCHIVED"].includes(row.status)) return { label: "查看状态", path };
  return { label: row.currentVersionNo ? "编辑草稿" : "继续构建", path };
}

function onRowCommand(command: string, row: any) {
  if (command === "copy") startCopy(row);
  else if (command === "detail") detail.value = row;
  else if (command === "code") void copyCode(row.code);
}
watch(filter, () => (detail.value = undefined), { deep: true });

// —— U08 已生效筛选 chips 回显：每枚可单独 ×，附一键清空 ——
const hasFilter = computed(() =>
  Object.values(filter).some((value) => String(value).trim() !== ""),
);
const chips = computed(() => {
  const list: { key: string; label: string; clear: () => void }[] = [];
  if (filter.keyword)
    list.push({ key: "keyword", label: `搜索：${filter.keyword}`, clear: () => (filter.keyword = "") });
  if (filter.status)
    list.push({ key: "status", label: `状态：${dictValue("app.status", filter.status)}`, clear: () => (filter.status = "") });
  if (filter.code)
    list.push({ key: "code", label: `编码：${filter.code}`, clear: () => (filter.code = "") });
  if (filter.domain)
    list.push({ key: "domain", label: `专业领域：${filter.domain}`, clear: () => (filter.domain = "") });
  if (filter.bizCategory)
    list.push({ key: "bizCategory", label: `业务分类：${filter.bizCategory}`, clear: () => (filter.bizCategory = "") });
  if (filter.tags)
    list.push({ key: "tags", label: `标签：${filter.tags}`, clear: () => (filter.tags = "") });
  return list;
});
function clearFilters() {
  filter.keyword = "";
  filter.status = "";
  filter.code = "";
  filter.domain = "";
  filter.bizCategory = "";
  filter.tags = "";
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
        title="智能体管理"
        subtitle="连接业务能力，持续验证每一次运行。"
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
        placeholder="搜索名称或运行编码"
        style="width: 16rem"
      />
      <!-- U16/U08：状态筛选=字典键集合生成的下拉（枚举字段不得文本框）。 -->
      <el-select
        v-model="filter.status"
        clearable
        placeholder="状态（默认不含归档）"
        aria-label="智能体状态"
        style="width: 12rem"
      >
        <el-option
          v-for="option in statusOptions"
          :key="option.value"
          :value="option.value"
          :label="option.label"
        />
      </el-select>
      <!-- 低频筛选折叠（规范 §2：基础 ≤3 常显，其余收「更多筛选」）。 -->
      <details class="more-filters">
        <summary>更多筛选</summary>
        <div class="more-fields">
          <el-input v-model="filter.code" clearable placeholder="应用编码" style="width: 12rem" />
          <el-input v-model="filter.domain" clearable placeholder="专业领域" style="width: 12rem" />
          <BusinessCategorySelect v-model="filter.bizCategory" />
          <el-input v-model="filter.tags" clearable placeholder="标签" style="width: 12rem" />
        </div>
      </details>
      <div class="list-toolbar">
        <el-button type="primary" v-permission="'edit'" @click="create()"
          >创建智能体</el-button
        >
        <el-button v-permission="'edit'" @click="quickBuildOpen = true"
          >从接口文档构建</el-button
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
    <el-table
      v-else
      :data="paginated"
      stripe
      height="100%"
      @sort-change="onSortChange"
    >
      <el-table-column v-if="columnCtx.colVisible('identity')" label="名称 / 编码" width="200" class-name="resource-identity-column">
        <template #default="{ row }">
          <RouterLink :to='{ name: "app-workspace", params: { code: row.code } }'>
            <strong class="resource-identity" :title="row.name">{{ row.name }}</strong>
            <div class="muted resource-identity" :title="row.code">{{ row.code }}</div>
          </RouterLink>
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('status')" label="状态" width="100">
        <template #default="{ row }">
          <StatusTag domain="app.status" :value="row.status" :label="row.currentVersionNo && (row.unpublishedChanges ?? row.status === 'DRAFT') && !['DISABLED', 'ARCHIVED'].includes(row.status) ? '待发布修改' : row.statusLabel" />
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('version')" label="在线版本" width="100" sortable="custom" prop="currentVersionNo" class-name="tabular-nums">
        <template #default="{ row }">
          {{ row.currentVersionNo ? "v" + row.currentVersionNo : "—" }}
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('effective')" label="目标环境 / 最近生效" width="165">
        <template #default="{ row }">
          <span>{{ row.publicationTarget === 'NON_PRODUCTION' ? '非生产' : row.publicationTarget === 'PRODUCTION' ? '生产' : '环境未记录' }}</span>
          <div class="muted" :title="row.lastEffectiveAt">{{ row.lastEffectiveAt ? displayTime(row.lastEffectiveAt) : row.currentVersionNo ? '时间未记录' : '尚未生效' }}</div>
        </template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('type')" prop="type" label="类型" width="80">
        <template #default="{ row }">{{ dictValue("app.type", row.type) }}</template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('domain')" label="专业领域" width="110">
        <template #default="{ row }">{{ dashText(row.domain) }}</template>
      </el-table-column>
      <el-table-column v-if="columnCtx.colVisible('bizCategory')" label="业务分类" width="110">
        <template #default="{ row }">{{ dashText(row.bizCategory) }}</template>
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
            <el-button v-if="auth.can('edit')" text @click="router.push(primaryAction(row).path)">{{ primaryAction(row).label }}</el-button>
            <el-button v-else text @click="router.push(`/apps/${row.code}/run`)"
              >运行</el-button
            >
            <!-- U08：行操作 ≤2 平铺，其余收「⋯」下拉（复制/查看详情）。 -->
            <el-dropdown trigger="click" @command="(command: string) => onRowCommand(command, row)">
              <el-button text class="table-row-more" aria-label="更多操作">⋯</el-button>
              <template #dropdown>
                <el-dropdown-item v-if="auth.can('edit')" @click="router.push(`/apps/${row.code}/run`)">运行</el-dropdown-item>
                <el-dropdown-item command="code">复制编码</el-dropdown-item>
                <el-dropdown-item v-if="auth.can('edit') && row.currentVersionNo" @click="router.push('/apps/' + encodeURIComponent(row.code))">版本与生命周期管理</el-dropdown-item>
                <el-dropdown-item command="copy" v-permission="'edit'">复制</el-dropdown-item>
                <el-dropdown-item command="detail">查看详情</el-dropdown-item>
              </template>
            </el-dropdown>
          </div>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState
          :variant="loadFailed ? 'error' : hasFilter ? 'filtered' : 'create'"
          :description="loadFailed ? '智能体列表暂不可用' : ''"
          :action-text="loadFailed ? '刷新重试' : hasFilter ? '清空筛选' : '创建智能体'"
          @action="loadFailed ? load() : hasFilter ? clearFilters() : create()"
        />
      </template>
    </el-table>
  </DataPage>
  <ResourceDetailPanel :detail="detail" />
  <!-- U04 一站式快速构建向导（八步：接口文档→技能→智能体→评测→发布→嵌入片段）；
       destroy-on-close 保证每次打开重新挂载（中途关闭由向导自身 localStorage 草稿续接）。 -->
  <el-dialog
    v-model="quickBuildOpen"
    title="从接口文档构建"
    fullscreen
    destroy-on-close
    append-to-body
    class="quick-build-dialog"
  >
    <QuickBuildWizard
      @close="quickBuildOpen = false"
      @finished="onQuickBuildFinished"
    />
  </el-dialog>
  <CreateApplicationDialog
    v-model="createOpen"
    :form="form"
    :busy="busy"
    :template-selection-enabled="templateSelectionEnabled"
    @save="save"
  />
  <CopyApplicationDialog
    :source="copySource"
    :code="copyForm.code"
    :name="copyForm.name"
    :busy="copying"
    :error="copyError"
    @update:source="copySource = $event"
    @update:code="copyForm.code = $event"
    @update:name="copyForm.name = $event"
    @copy="copyApplication"
  />
</template>

<style scoped>
/* U08：低频筛选折叠（规范 §2 查询区行） */
.more-filters {
  flex-basis: 100%;
}
.more-filters summary {
  cursor: pointer;
  font-size: var(--text-meta, 13px);
  color: var(--muted);
  margin-bottom: var(--sp-2);
}
.more-fields {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-3);
}
/* U08：行操作「⋯」更多按钮（视觉与平铺按钮对齐） */
.table-row-more {
  font-weight: 700;
  letter-spacing: 2px;
}
</style>
