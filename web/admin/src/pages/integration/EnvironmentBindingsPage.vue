<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from "vue";
import PageHeader from "../../PageHeader.vue";
import PageError from "../../PageError.vue";
import DataPage from "../../../../shared/components/DataPage.vue";
import TableSkeleton from "../../../../shared/components/TableSkeleton.vue";
import EmptyState from "../../../../shared/components/EmptyState.vue";
import StatusTag from "../../../../shared/components/StatusTag.vue";
import SchemaForm from "../../../../shared/components/SchemaForm.vue";
import { usePageOperation, usePageTitle } from "../../usePageOperation";
import { integrationClient } from "../../../../shared/api";
import { dictOptions, dictValue } from "../../../../shared/dict";
import {
  ENVIRONMENTS,
  actionError,
  environmentLabel,
  nextRequestId,
  parseBindings,
  type EnvironmentBinding,
} from "./integration-console";

// F3-4 集成控制台嵌入模式（前端稿 §5.7）：embedded 时页头由控制台承载（本页无智能体
// 上下文——环境绑定全局共享）；缺省 standalone 行为不变。
// U11：面板挂 DataPage 四段模型（状态字典筛选+chips）；创建绑定的 3 个 JSON 字段
// （runtimeRef/originPolicy/healthPolicy）改 SchemaForm 结构化录入——载荷与旧
// JSON.parse 逐字段等价，「源码」切换保留 JSON 兜底（U11-11/12）。
const props = defineProps<{ embedded?: boolean }>();
if (!props.embedded) usePageTitle(() => "环境绑定");
const { auth, api, busy, error, trace, operation, success } = usePageOperation();
const client = integrationClient(api);
const rows = ref<EnvironmentBinding[]>([]);
const selected = ref("");
const detail = computed(() => rows.value.find((row) => row.bindingId === selected.value) ?? null);

// U11：状态筛选（枚举下拉=字典域选项）+ chips 回显。
const statusFilter = ref("");
const statusOptions = dictOptions("integration.status");
const filteredRows = computed(() =>
  rows.value.filter((row) => !statusFilter.value || row.status === statusFilter.value),
);
const hasFilter = computed(() => Boolean(statusFilter.value));
function clearFilters() {
  statusFilter.value = "";
}

// —— 创建绑定草稿：结构化字段直绑（字段一律 unknown，与旧 parseJson() 返回类型一致） ——
const draft = reactive({
  bindingId: "",
  environment: "production",
  connectionProfileId: "",
  connectionProfileRev: 1,
  baseEndpoint: "",
  secretRef: "",
  runtimeRef: {} as unknown,
  originPolicy: [] as unknown,
  healthPolicy: {} as unknown,
});

// 字段 Schema（contracts/configuration-profile.md §嵌套结构采纳回写：
// runtimeRef={runner?,namespace?,engine?}、healthPolicy={path?,intervalSeconds?,timeoutMs?}；
// originPolicy=来源精确匹配 origin 列表。不设 required——提交强校验仍在服务端）。
const stringArray = { type: "array", items: { type: "string" } };
const runtimeRefSchema = {
  type: "object",
  properties: {
    runner: { type: "string" },
    namespace: { type: "string" },
    engine: { type: "string" },
  },
};
const healthPolicySchema = {
  type: "object",
  properties: {
    path: { type: "string" },
    intervalSeconds: { type: "integer", minimum: 1 },
    timeoutMs: { type: "integer", minimum: 1 },
  },
};

const bindingIdInput = ref<{ focus: () => void } | null>(null);
function focusDraftForm() {
  bindingIdInput.value?.focus();
}

async function load() {
  if (busy.value) return;
  await operation(async () => {
    rows.value = parseBindings(await client.environmentBindings());
  });
}

async function save() {
  if (busy.value) return;
  await operation(async () => {
    try {
      await client.createEnvironmentBinding({
        bindingId: draft.bindingId.trim(),
        environment: draft.environment,
        connectionProfileId: draft.connectionProfileId.trim(),
        connectionProfileRev: Number(draft.connectionProfileRev),
        baseEndpoint: draft.baseEndpoint.trim(),
        secretRef: draft.secretRef.trim(),
        // 载荷与旧 JSON.parse(textarea) 逐字段一致：对象/数组原样提交（U11-11）。
        runtimeRef: draft.runtimeRef,
        originPolicy: draft.originPolicy,
        healthPolicy: draft.healthPolicy,
        requestId: nextRequestId(),
      });
    } catch (failure) {
      throw new Error(actionError(failure));
    }
    success("环境绑定草稿已创建；批准后才参与运行解析");
    draft.bindingId = "";
    draft.secretRef = "";
    draft.runtimeRef = {};
    draft.originPolicy = [];
    draft.healthPolicy = {};
    await load();
  });
}

async function transition(binding: EnvironmentBinding, action: "approve" | "disable") {
  if (busy.value) return;
  await operation(async () => {
    const body = { expectedRev: binding.currentRev, requestId: nextRequestId() };
    try {
      if (action === "approve") await client.approveEnvironmentBinding(binding.bindingId, body);
      else await client.disableEnvironmentBinding(binding.bindingId, body);
    } catch (failure) {
      throw new Error(actionError(failure));
    }
    success(action === "approve" ? "环境绑定已批准" : "环境绑定已停用；激活引用时会复核失败");
    await load();
  });
}

watch(selected, () => { draft.secretRef = ""; });
onMounted(load);
</script>

<template>
  <!-- U11：DataPage 四段模型（D3 配置发布面板同构）；整表装载无服务端分页，total=null。 -->
  <DataPage :total="null">
    <template #header>
      <PageHeader v-if="!embedded" title="环境绑定" subtitle="把已批准连接档案钉到环境与物理端点；密钥只以引用保存，界面不回显。" :busy="busy" @refresh="load" />
    </template>
    <template #error>
      <PageError :error="error" :trace="trace" />
    </template>
    <template #filters>
      <p class="muted filter-note">NONE 鉴权须将密钥引用留空；其它鉴权只填引用（如 <code>env:ERP_PROD_TOKEN</code>）。服务端按批准的连接档案校验，不保存凭据明文。</p>
      <el-select
        v-model="statusFilter"
        clearable
        placeholder="状态"
        aria-label="环境绑定状态筛选"
        style="width: 10rem"
      >
        <el-option v-for="option in statusOptions" :key="option.value" :value="option.value" :label="option.label" />
      </el-select>
    </template>
    <template #chips>
      <el-tag v-if="statusFilter" closable @close="clearFilters()">状态：{{ dictValue("integration.status", statusFilter) }}</el-tag>
      <el-button v-if="hasFilter" text size="small" @click="clearFilters">清空全部</el-button>
    </template>
    <div class="page-scroll">
      <div class="grid">
        <section class="panel" aria-label="环境绑定列表">
          <TableSkeleton v-if="busy && !rows.length" :rows="4" />
          <EmptyState
            v-else-if="!rows.length"
            variant="create"
            description="没有环境绑定。请先创建并批准连接档案，再把档案钉到环境与端点。"
            action-text="创建第一条环境绑定"
            @action="focusDraftForm"
          />
          <EmptyState
            v-else-if="!filteredRows.length"
            variant="filtered"
            description="没有匹配的环境绑定，请调整状态筛选。"
            @action="clearFilters"
          />
          <article
            v-for="row in filteredRows"
            :key="row.bindingId"
            class="card"
            :class="{ selected: selected === row.bindingId }"
          >
            <h2>{{ row.bindingId }}</h2>
            <p>
              <StatusTag domain="integration.status" :value="row.status" />
              <span class="muted">当前修订 {{ row.currentRev }}</span>
            </p>
            <p class="muted">{{ environmentLabel(row.revisions[0]?.environment) === "—" ? "未声明环境" : environmentLabel(row.revisions[0]?.environment) }} · 连接 {{ row.revisions[0]?.connectionProfileId || "—" }}</p>
            <el-button :disabled="busy" @click="selected = row.bindingId">查看修订</el-button>
          </article>
        </section>
        <section v-if="detail" class="panel" aria-label="环境绑定修订">
          <h2>{{ detail.bindingId }}</h2>
          <p class="muted">更新 {{ detail.updatedAt || detail.createdAt }} · 创建者 {{ detail.createdBy || "未知" }}</p>
          <el-table :data="detail.revisions" size="small">
            <el-table-column prop="bindingRev" label="修订" width="70" />
            <el-table-column label="环境" width="110">
              <template #default="{ row }">{{ environmentLabel(row.environment) }}</template>
            </el-table-column>
            <el-table-column prop="connectionProfileId" label="连接档案" min-width="150" />
            <el-table-column prop="connectionProfileRev" label="档案修订" width="90" />
            <el-table-column label="密钥" width="100">
              <template #default="{ row }">{{ row.hasSecret ? "已配置引用" : "未配置" }}</template>
            </el-table-column>
          </el-table>
          <div v-if="auth.can('admin')" class="actions">
            <el-button type="primary" :disabled="busy || detail.status === 'APPROVED'" @click="transition(detail, 'approve')">批准当前修订</el-button>
            <el-button :disabled="busy || detail.status === 'DISABLED'" @click="transition(detail, 'disable')">停用</el-button>
          </div>
        </section>
        <aside v-else class="panel" aria-label="创建绑定草稿">
          <h2>创建绑定草稿</h2>
          <el-form label-position="top">
            <el-form-item label="绑定 ID">
              <el-input ref="bindingIdInput" v-model="draft.bindingId" maxlength="64" />
            </el-form-item>
            <el-form-item label="环境">
              <el-select v-model="draft.environment">
                <el-option v-for="environment in ENVIRONMENTS" :key="environment" :label="environmentLabel(environment)" :value="environment" />
              </el-select>
            </el-form-item>
            <el-form-item label="连接档案 ID"><el-input v-model="draft.connectionProfileId" maxlength="64" /></el-form-item>
            <el-form-item label="连接档案修订"><el-input-number v-model="draft.connectionProfileRev" :min="1" /></el-form-item>
            <el-form-item label="物理端点"><el-input v-model="draft.baseEndpoint" placeholder="https://erp.example.com" /></el-form-item>
            <el-form-item label="密钥引用"><el-input v-model="draft.secretRef" placeholder="NONE 鉴权留空；其它如 env:ERP_PROD_TOKEN" /></el-form-item>
            <el-form-item label="运行引用">
              <SchemaForm v-model="draft.runtimeRef" :schema="runtimeRefSchema" label="运行引用" root-hint="runner / namespace / engine 声明受控执行位置；留空对象表示沿用既有适配器路径。" />
            </el-form-item>
            <el-form-item label="来源策略">
              <SchemaForm v-model="draft.originPolicy" :schema="stringArray" label="来源策略" root-hint="允许的精确 origin 列表；空数组表示未声明。" />
            </el-form-item>
            <el-form-item label="健康检查">
              <SchemaForm v-model="draft.healthPolicy" :schema="healthPolicySchema" label="健康检查" root-hint="path / intervalSeconds / timeoutMs；健康探针只读，不影响解析。" />
            </el-form-item>
            <el-button type="primary" :disabled="busy" @click="save">保存草稿</el-button>
          </el-form>
        </aside>
      </div>
    </div>
  </DataPage>
</template>

<style scoped>
/* U11：DataPage 四段模型；动效 token 用于卡片 hover 过渡（reduced-motion 全局开关兜底）。 */
.page-scroll { height: 100%; overflow-y: auto; min-height: 0; }
.grid { display: grid; grid-template-columns: minmax(260px, 1fr) minmax(320px, 1.4fr); gap: 16px; }
.panel { border: 1px solid var(--el-border-color); border-radius: 8px; padding: 16px; min-width: 0; }
.card { padding: 12px 0; border-bottom: 1px solid var(--el-border-color-lighter); transition: background-color var(--motion-fast, 120ms) var(--motion-ease, ease); }
.card:hover { background: var(--el-fill-color-lighter); }
.card.selected { background: var(--el-fill-color-light); }
.card p { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.actions { display: flex; gap: 8px; margin-top: 12px; }
.muted { color: var(--el-text-color-secondary); }
.filter-note { margin: 0; flex: 1 1 100%; }
code { overflow-wrap: anywhere; }
</style>
