<script setup lang="ts">
import { computed, nextTick, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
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
import ResourceDetailPanel from "./resources/ResourceDetailPanel.vue";
import { preparePromptTemplate, type PromptTemplateForm } from "./resources/prompt-template-form";
import { displayTime } from "./resources/resource-format";
import { useResourceList } from "./resources/useResourceList";

usePageTitle(() => "提示词模板");
const route = useRoute();
const router = useRouter();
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
// U10：概念引导条「直达」目标分区（编辑/试渲染/版本与发布），经 prop 传给详情工作台。
const focusSection = ref<string>();
async function openDetail(row: TemplateSummary, section?: string) {
  detail.value = row;
  focusSection.value = section;
  await nextTick();
  detailSection.value?.scrollIntoView({ block: "nearest" });
}

// U10：编排选择器（U05 卡片墙）「预览」跳转锚——#/model/prompt-templates?focus=<code>
// 直达该模板详情工作台，不新增路由。
watch(
  () => route.query.focus,
  (focus) => {
    const code = typeof focus === "string" ? focus : "";
    if (!code) return;
    void openDetail({ code, name: code });
  },
  { immediate: true },
);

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

// —— U10 概念引导条：链路三段文案照抄执行卡 §4（页面照抄，唯一权威=卡面）；
// 每环节可点击直达对应页面/分区锚点。 ——
const guideOpen = ref(true);
function guideFocus(section: string) {
  if (!detail.value) {
    ElMessage.info("请先在列表中点击「查看详情」打开一个模板");
    return;
  }
  void openDetail(detail.value, section);
}
function guideApps() {
  void router.push("/apps");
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
      <!-- U10 概念引导条：固定可折叠；三段文案照抄执行卡 §4 -->
      <aside class="concept-guide" aria-label="提示词模板概念引导">
        <div class="guide-head">
          <button
            type="button"
            class="guide-toggle"
            :aria-expanded="guideOpen"
            @click="guideOpen = !guideOpen"
          >
            {{ guideOpen ? "▾" : "▸" }} 提示词模板是怎么生效的？
          </button>
          <span class="guide-chain">
            <button type="button" class="guide-step" @click="create()">登记草稿</button>
            <span class="guide-arrow">→</span>
            <button type="button" class="guide-step" @click="guideFocus('release')">发布版本</button>
            <span class="guide-arrow">→</span>
            <button type="button" class="guide-step" @click="guideApps()">智能体引用「模板+版本」</button>
            <span class="guide-arrow">→</span>
            <button type="button" class="guide-step" @click="guideApps()">随发布冻结</button>
            <span class="guide-arrow">→</span>
            <button type="button" class="guide-step" @click="guideFocus('edit')"
              >改模板须发新版本+重新发布才生效</button
            >
          </span>
        </div>
        <dl v-if="guideOpen" class="guide-body">
          <div class="guide-item">
            <dt>什么是提示词模板</dt>
            <dd>
              给智能体的“行为说明书”——人设、工作流程、输出格式要求。模板里的
              <code v-pre>{{变量}}</code>
              在运行时由用户输入和上下文填充。
            </dd>
          </div>
          <div class="guide-item">
            <dt>怎么生效</dt>
            <dd>
              在这里发布版本 →
              <button type="button" class="guide-link" @click="guideApps()"
                >智能体编排里引用「模板+精确版本」</button
              >
              → 智能体发布时该版本被冻结 → 会话按冻结版本执行。
            </dd>
          </div>
          <div class="guide-item">
            <dt>改了会怎样</dt>
            <dd>
              改模板=新草稿版本；已发布的智能体<strong>不受影响</strong>，需要引用新版本并重新发布智能体才生效。
            </dd>
          </div>
        </dl>
      </aside>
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
    <ResourceDetailPanel
      :key="detail.code"
      :detail="detail"
      kind="template"
      :focus-section="focusSection"
    />
  </section>
  <CreatePromptTemplateDialog
    v-model="createOpen"
    :form="form"
    :busy="busy"
    @save="save"
  />
</template>

<style scoped>
/* U10 概念引导条：固定页首、可折叠；文案与链路步骤均为可点直达。 */
.concept-guide {
  margin-top: var(--sp-2);
  padding: var(--sp-2) var(--sp-3);
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface-2);
}
.guide-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-2) var(--sp-3);
}
.guide-toggle {
  border: none;
  background: transparent;
  color: var(--ink);
  font-size: var(--text-body);
  font-weight: 600;
  cursor: pointer;
  padding: 0;
}
.guide-toggle:focus-visible {
  outline: 2px solid var(--brand-primary);
  outline-offset: 1px;
  border-radius: 2px;
}
.guide-chain {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-1) var(--sp-1);
  font-size: var(--text-meta);
  color: var(--muted);
}
.guide-step {
  border: 1px solid var(--line);
  border-radius: 999px;
  background: var(--surface);
  color: var(--brand-primary-dark);
  font-size: var(--text-meta);
  padding: 0.1rem 0.6rem;
  cursor: pointer;
}
.guide-step:hover {
  border-color: var(--brand-primary);
}
.guide-step:focus-visible {
  outline: 2px solid var(--brand-primary);
  outline-offset: 1px;
}
.guide-arrow {
  color: var(--muted);
}
.guide-body {
  margin: var(--sp-2) 0 0;
  display: flex;
  flex-direction: column;
  gap: var(--sp-1);
}
.guide-item {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-1) var(--sp-2);
  font-size: var(--text-meta);
  line-height: 1.7;
}
.guide-item dt {
  font-weight: 600;
  color: var(--brand-primary-dark);
  white-space: nowrap;
}
.guide-item dd {
  margin: 0;
  color: var(--ink);
  overflow-wrap: anywhere;
}
.guide-item code {
  font-family: var(--font-mono);
  color: var(--brand-primary-dark);
}
.guide-link {
  border: none;
  background: transparent;
  color: var(--brand-primary-dark);
  cursor: pointer;
  padding: 0;
  font-size: inherit;
  text-decoration: underline;
  text-underline-offset: 2px;
}
.guide-link:focus-visible {
  outline: 2px solid var(--brand-primary);
  outline-offset: 1px;
  border-radius: 2px;
}
</style>
