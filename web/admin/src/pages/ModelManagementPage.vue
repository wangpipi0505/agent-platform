<script setup lang="ts">
import { rememberSelfCheck } from "../model-self-check-receipt";
// F3-4 模型管理（前端稿 §5.8）：供应商+条目两级跳转合并为 master-detail 一页——
// 左供应商列表（连通状态点：由既有 status/credentialStatus 字段推导，不新增 mock 场景），
// 右该供应商条目表格+连通测试（复用既有 /test 调用）。供应商选择经路由 query（?provider=）
// 持久；旧 /model/providers/:providerId/entries 深链 redirect 映射为 ?provider=<id>。
// 旧 ProvidersPage/ModelEntriesPage 文件保留为回归锚，仅路由与菜单收敛。
// U08（列表页规范 V2）：整页挂 DataPage（四段模型）；条目表=列显隐/本地排序/骨架屏/
// tabular-nums/空值占位；条目关键词筛选+chips 回显；分页 20/50/100。
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import PageHeader from "../PageHeader.vue";
import { usePageOperation, usePageTitle } from "../usePageOperation";
import DataPage from "../../../shared/components/DataPage.vue";
import ErrorBanner from "../../../shared/components/ErrorBanner.vue";
import EmptyState from "../../../shared/components/EmptyState.vue";
import StatusTag from "../../../shared/components/StatusTag.vue";
import TableSkeleton from "../../../shared/components/TableSkeleton.vue";
import { useDataPageColumns } from "../../../shared/hooks/useDataPageColumns";
import { useLocalSort } from "../../../shared/hooks/useLocalSort";
import CreateModelEntryDialog from "./resources/CreateModelEntryDialog.vue";
import CreateProviderDialog from "./resources/CreateProviderDialog.vue";
import ResourceDetailPanel from "./resources/ResourceDetailPanel.vue";
import { dashText, displayTime } from "./resources/resource-format";

usePageTitle(() => "模型管理");
const { auth, api, busy, error, trace, operation, success } = usePageOperation();
const route = useRoute();
const router = useRouter();

const providers = ref<any[]>([]);
const entries = ref<any[]>([]);
const detail = ref<any>();
const createProviderOpen = ref(false);
const providerForm = ref<any>({});
const createEntryOpen = ref(false);
const entryForm = ref<any>({});
const editingId = ref<string | number | null>(null);
const demoMode = typeof import.meta.env.VITE_MOCK === "string" && import.meta.env.VITE_MOCK !== "false";

/** master-detail 选中态：query ?provider= 是唯一事实源（持久+可深链）。 */
const selectedId = computed(() => (typeof route.query.provider === "string" ? route.query.provider : ""));
const selectedProvider = computed(
  () => providers.value.find((provider) => String(provider.id) === selectedId.value) ?? null,
);
const providerEntries = computed(() =>
  entries.value.filter((row) => String(row.providerId) === String(selectedProvider.value?.id)),
);
// U08：条目关键词筛选（客户端过滤）+ 分页 20/50/100。
const entryKeyword = ref("");
const filteredEntries = computed(() =>
  providerEntries.value.filter(
    (row) =>
      !entryKeyword.value.trim() ||
      [row.displayName, row.modelName].some((field) =>
        String(field || "").toLowerCase().includes(entryKeyword.value.trim().toLowerCase()),
      ),
  ),
);
const page = ref(1);
const pageSize = ref(20);
const sortedEntries = computed(() =>
  filteredEntries.value.map((row: any) => ({
    ...row,
    _updatedAt: row.updatedAt || row.createdAt || "",
  })),
);
const { sorted, onSortChange } = useLocalSort(sortedEntries, "_updatedAt");
const paginatedEntries = computed(() =>
  sorted.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
);
function resetPage() {
  page.value = 1;
}
watch([selectedId, entryKeyword, pageSize], resetPage);
const entryHasFilter = computed(() => Boolean(entryKeyword.value.trim()));
/** U11：空态「清除筛选」CTA——与 chips 的 clear 同语义。 */
function clearEntryKeyword() {
  entryKeyword.value = "";
}

// U08：条目表列显隐（齿轮弹层，偏好 localStorage 按页面键）。
const entryColumns = [
  { key: "identity", label: "名称 / 模型", locked: true },
  { key: "status", label: "状态", locked: true },
  { key: "capabilities", label: "能力" },
  { key: "context", label: "上下文 / 输出" },
  { key: "updatedAt", label: "更新于", locked: true },
  { key: "actions", label: "操作", locked: true },
];
const columnCtx = useDataPageColumns(entryColumns, "model-management");

// —— U08 已生效筛选 chips 回显（条目关键词）——
const entryChips = computed(() =>
  entryKeyword.value.trim()
    ? [{ key: "keyword", label: `搜索：${entryKeyword.value.trim()}`, clear: () => (entryKeyword.value = "") }]
    : [],
);

function entriesOf(provider: any) {
  return entries.value.filter((row) => String(row.providerId) === String(provider.id)).length;
}
function chooseProvider(id: string | number) {
  void router.replace({ query: { ...route.query, provider: String(id) } });
}

/** 连通状态点：只用既有字段推导——ACTIVE+凭据引用已配置=绿，ACTIVE 缺引用=黄，其余=灰。 */
type Connectivity = "ok" | "warn" | "off";
function connectivityOf(provider: any): Connectivity {
  if (provider.status !== "ACTIVE") return "off";
  return provider.credentialStatus === "SET" ? "ok" : "warn";
}
const connectivityText: Record<Connectivity, string> = {
  ok: "启用中，凭据引用已配置",
  warn: "启用中，凭据引用未配置（连通测试可能失败）",
  off: "非启用状态",
};

async function load() {
  if (!auth.token) return;
  await operation(async () => {
    const [providerBody, entryBody] = await Promise.all([
      api<any>("/admin/model-providers"),
      api<any>("/admin/model-entries"),
    ]);
    providers.value = Array.isArray(providerBody) ? providerBody : Array.isArray(providerBody?.items) ? providerBody.items : [];
    entries.value = Array.isArray(entryBody) ? entryBody : Array.isArray(entryBody?.items) ? entryBody.items : [];
    // 深链/初始无有效选择时回落到第一个供应商
    if ((!selectedId.value || !providers.value.some((provider) => String(provider.id) === selectedId.value))
      && providers.value.length) {
      chooseProvider(providers.value[0].id);
    }
  });
}

/** 连通测试：复用既有供应商测试调用；结果与旧页一致经 ResourceDetailPanel 呈现。 */
async function testProvider(row: any) {
  await operation(async () => {
    detail.value = await api(`/admin/model-providers/${row.id}/test`, "POST");
    success("连接测试已返回");
  });
}
/** 条目自检：复用既有条目自检调用与判定口径。 */
async function testEntry(row: any) {
  await operation(async () => {
    const result = await api<any>(`/admin/model-entries/${row.id}/test`, "POST");
    rememberSelfCheck(auth, row.id, result);
    if (!result?.ok)
      throw new Error(
        [result?.stage, result?.reason].filter(Boolean).join("：") || "模型条目自检未通过",
      );
    const checks = (result.checks || []) as any[];
    const passed = checks.filter((check) => check.status === "PASS").length;
    success(`自检通过：${result.model || "模型"}，${result.latencyMs}ms，${passed}/${checks.length} 项检查通过`);
  });
}

function createProvider() {
  providerForm.value = {
    code: "",
    name: "",
    protocol: "OPENAI_COMPATIBLE",
    baseUrl: "",
    secretRef: "",
    trustLabels: [],
  };
  createProviderOpen.value = true;
}
async function saveProvider() {
  await operation(async () => {
    if (!providerForm.value.code?.trim()) throw new Error("请填写编码");
    await api("/admin/model-providers", "POST", providerForm.value);
    createProviderOpen.value = false;
    success("已保存");
    await load();
  });
}

async function createEntry() {
  editingId.value = null;
  await operation(async () => {
    if (!providers.value.length) providers.value = await api<any[]>("/admin/model-providers");
    entryForm.value = {
      providerId: selectedProvider.value
        ? (demoMode ? selectedProvider.value.id : Number(selectedProvider.value.id))
        : null,
      modelName: "",
      displayName: "",
      contextWindow: 8192,
      maxOutputTokens: 2048,
      capabilities: ["chat"],
      tokenizerUrl: "",
    };
    createEntryOpen.value = true;
  });
}
function editEntry(row: any) {
  editingId.value = row.id;
  entryForm.value = {
    providerId: row.providerId,
    modelName: row.modelName ?? row.modelId,
    displayName: row.displayName,
    contextWindow: row.contextWindow,
    maxOutputTokens: row.maxOutputTokens,
    capabilities: [...(row.capabilities ?? [])],
  };
  createEntryOpen.value = true;
}
async function saveEntry() {
  await operation(async () => {
    if (demoMode && !providers.value.some((provider) => String(provider.id) === String(entryForm.value.providerId)))
      throw new Error("请选择已登记的供应商");
    for (const key of demoMode ? ["contextWindow", "maxOutputTokens"] : ["providerId", "contextWindow", "maxOutputTokens"]) {
      entryForm.value[key] = Number(entryForm.value[key]);
      if (!Number.isFinite(entryForm.value[key]) || entryForm.value[key] <= 0)
        throw new Error(`${key} 必须是正数`);
    }
    if (!entryForm.value.modelName?.trim()) throw new Error("请填写模型调用名称");
    if (editingId.value === null) {
      await api("/admin/model-entries", "POST", entryForm.value);
    } else {
      // 列表不返回 tokenizerUrl。更新时仅提交可编辑字段，保留服务端配置。
      const { modelName, displayName, contextWindow, maxOutputTokens, capabilities } = entryForm.value;
      await api(`/admin/model-entries/${encodeURIComponent(editingId.value)}`, "PUT", {
        modelName, displayName, contextWindow, maxOutputTokens, capabilities,
      });
    }
    createEntryOpen.value = false;
    success("已保存");
    await load();
  });
}

// 选中态失效时由 selectedProvider 计算属性自然回落为 null，模板空态兜底，无需额外清理。
onMounted(load);
</script>

<template>
  <DataPage :total="null" :column-ctx="columnCtx" storage-key="model-management">
    <template #header>
      <PageHeader
        title="模型管理"
        subtitle="供应商与模型条目合并管理：左侧选供应商，右侧维护条目并测试连通，不再两级跳转。"
        :busy="busy"
        @refresh="load"
      />
    </template>
    <template #error>
      <ErrorBanner :error="error" :trace="trace" />
    </template>

    <div class="page-scroll master-detail">
      <aside class="master panel" aria-label="供应商列表">
        <div class="list-toolbar">
          <span class="muted">供应商 {{ providers.length }}</span>
          <el-button v-permission="'admin'" @click="createProvider()">添加供应商</el-button>
        </div>
        <TableSkeleton v-if="busy && !providers.length" :rows="4" />
        <EmptyState
          v-else-if="!providers.length"
          :variant="error ? 'error' : 'create'"
          :description="error ? '服务暂不可用，请刷新重试' : '暂无供应商；添加后配置模型条目。'"
          :action-text="error ? '刷新重试' : '添加供应商'"
          @action="error ? load() : createProvider()"
        />
        <button
          v-for="provider in providers"
          :key="provider.id"
          type="button"
          class="provider-item"
          :class="{ selected: String(provider.id) === selectedId }"
          :aria-current="String(provider.id) === selectedId ? 'true' : undefined"
          @click="chooseProvider(provider.id)"
        >
          <span
            class="dot"
            :class="connectivityOf(provider)"
            :title="connectivityText[connectivityOf(provider)]"
            aria-hidden="true"
          ></span>
          <span class="provider-main">
            <strong>{{ provider.name }}</strong>
            <span class="muted">
              {{ provider.code }}
              <!-- AP-S06：fixture 演示数据带可区分标识，不与“可用”状态混同。 -->
              <el-tag v-if="provider.source === 'FIXTURE'" size="small" type="warning" effect="plain">内置</el-tag>
            </span>
            <span class="muted tabular-nums">{{ entriesOf(provider) }} 条目 · {{ provider.protocol }}</span>
          </span>
        </button>
      </aside>

      <section class="detail panel" aria-label="供应商条目">
        <template v-if="selectedProvider">
          <div class="detail-head">
            <div>
              <h2>
                <span
                  class="dot"
                  :class="connectivityOf(selectedProvider)"
                  :title="connectivityText[connectivityOf(selectedProvider)]"
                ></span>
                {{ selectedProvider.name }}
                <span class="muted">{{ selectedProvider.code }} · {{ selectedProvider.protocol }}</span>
              </h2>
              <p class="muted tabular-nums">{{ selectedProvider.baseUrl }} · 条目 {{ providerEntries.length }}</p>
            </div>
            <div class="actions">
              <el-button type="primary" v-permission="'admin'" @click="createEntry()">添加模型条目</el-button>
              <el-button :disabled="busy" v-permission="'admin'" @click="testProvider(selectedProvider)">连通测试</el-button>
              <el-button :disabled="busy" @click="detail = selectedProvider">供应商详情</el-button>
            </div>
          </div>
          <!-- U08：条目关键词筛选 + 已生效 chips 回显 -->
          <div class="entry-filters">
            <el-input
              v-model="entryKeyword"
              clearable
              placeholder="搜索模型显示名称或调用名称"
              style="width: 16rem"
            />
            <el-tag
              v-for="chip in entryChips"
              :key="chip.key"
              closable
              @close="chip.clear()"
              >{{ chip.label }}</el-tag
            >
          </div>
          <TableSkeleton v-if="busy && !entries.length" :rows="4" />
          <EmptyState
            v-else-if="!providerEntries.length"
            variant="create"
            description="该供应商暂无模型条目。"
            action-text="添加模型条目"
            @action="createEntry()"
          />
          <EmptyState
            v-else-if="!filteredEntries.length"
            variant="filtered"
            description="没有匹配的模型条目，请调整搜索关键词。"
            @action="clearEntryKeyword()"
          />
          <el-table
            v-else
            :data="paginatedEntries"
            stripe
            height="100%"
            @sort-change="onSortChange"
          >
            <el-table-column v-if="columnCtx.colVisible('identity')" label="名称 / 模型" width="200" class-name="resource-identity-column">
              <template #default="{ row }">
                <strong class="resource-identity" :title="row.displayName || row.modelName">{{ row.displayName || row.modelName }}</strong>
                <div class="muted resource-identity" :title="row.modelName">{{ row.modelName }}</div>
              </template>
            </el-table-column>
            <el-table-column v-if="columnCtx.colVisible('status')" label="状态" width="100">
              <template #default="{ row }">
                <StatusTag domain="resource.status" :value="row.status" :label="row.statusLabel" />
              </template>
            </el-table-column>
            <el-table-column v-if="columnCtx.colVisible('capabilities')" label="能力" min-width="160">
              <template #default="{ row }">{{ Array.isArray(row.capabilities) ? row.capabilities.join(", ") : "—" }}</template>
            </el-table-column>
            <el-table-column
              v-if="columnCtx.colVisible('context')"
              label="上下文 / 输出"
              width="150"
              sortable="custom"
              prop="contextWindow"
              class-name="tabular-nums"
            >
              <template #default="{ row }">{{ dashText(row.contextWindow) }} / {{ dashText(row.maxOutputTokens) }}</template>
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
            <el-table-column v-if="columnCtx.colVisible('actions')" label="操作" fixed="right" width="230">
              <template #default="{ row }">
                <div class="table-row-actions">
                  <el-button text v-permission="'admin'" @click="testEntry(row)">自检</el-button>
                  <el-button text v-permission="'admin'" @click="editEntry(row)">编辑</el-button>
                  <el-button text @click="detail = row">查看详情</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
          <div v-if="filteredEntries.length" class="entry-pagination">
            <el-pagination
              :current-page="page"
              v-model:page-size="pageSize"
              :page-sizes="[20, 50, 100]"
              :total="filteredEntries.length"
              layout="total, sizes, prev, pager, next, jumper"
              @update:current-page="(value: number) => (page = value)"
            />
          </div>
        </template>
        <EmptyState v-else-if="providers.length" variant="filtered" description="请选择左侧供应商查看条目。" action-text="" />
      </section>
    </div>
  </DataPage>

  <ResourceDetailPanel :detail="detail" />
  <CreateProviderDialog v-model="createProviderOpen" :form="providerForm" :busy="busy" @save="saveProvider" />
  <CreateModelEntryDialog v-model="createEntryOpen" :editing="editingId !== null" :form="entryForm" :providers="providers" :busy="busy" @save="saveEntry" />
</template>

<style scoped>
.master-detail {
  height: 100%;
  display: grid;
  grid-template-columns: 300px minmax(0, 1fr);
  gap: var(--sp-4);
  align-items: start;
}
.panel { border: 1px solid var(--line); border-radius: 8px; padding: var(--sp-4); }
.master { display: flex; flex-direction: column; gap: var(--sp-2); }
.provider-item {
  display: flex;
  gap: var(--sp-3);
  align-items: flex-start;
  padding: var(--sp-2) var(--sp-3);
  text-align: left;
  font: inherit;
  color: var(--ink);
  background: var(--surface-2);
  border: 1px solid var(--line);
  border-radius: 8px;
  cursor: pointer;
}
.provider-item:hover { border-color: var(--brand-primary); }
.provider-item.selected {
  background: var(--nav-active-bg);
  border-color: var(--brand-primary);
  color: var(--nav-text-active);
}
.provider-main { display: flex; flex-direction: column; gap: var(--sp-1); font-size: var(--text-body); }
.dot {
  flex: none;
  width: 0.5rem;
  height: 0.5rem;
  margin-top: 0.375rem;
  border-radius: 50%;
  background: var(--st-wait);
}
.dot.ok { background: var(--st-ok); }
.dot.warn { background: var(--st-suspend); }
.dot.off { background: var(--st-wait); }
.detail { display: flex; flex-direction: column; min-height: 0; }
.detail-head { display: flex; justify-content: space-between; align-items: flex-start; gap: var(--sp-3); margin-bottom: var(--sp-3); }
.detail-head h2 { display: flex; align-items: center; gap: var(--sp-2); font-size: var(--text-module); margin: 0 0 var(--sp-1); }
.detail-head .dot { margin-top: 0; }
.actions { display: flex; gap: var(--sp-2); flex-wrap: wrap; }
.entry-filters {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-2);
  align-items: center;
  margin-bottom: var(--sp-3);
}
.entry-pagination {
  display: flex;
  justify-content: flex-end;
  padding-top: var(--sp-3);
}
.muted { color: var(--muted); }
@media (max-width: 900px) {
  .master-detail { grid-template-columns: minmax(0, 1fr); }
}
</style>
