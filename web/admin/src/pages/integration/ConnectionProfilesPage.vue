<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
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
import { icon } from "../../../../shared/icons";
import {
  actionError,
  nextRequestId,
  parseConnections,
  type ConnectionProfile,
} from "./integration-console";

// F3-4 集成控制台嵌入模式（前端稿 §5.7）：embedded 时页头由控制台承载（本页无智能体
// 上下文——连接档案全局共享）；缺省 standalone 行为不变。
// U11：面板挂 DataPage 四段模型（状态字典筛选+chips+列内 EmptyState）；创建草稿的
// 7 个 JSON 字段改 SchemaForm 表单化录入（结构化对象直绑，载荷与旧 JSON.parse 逐字段
// 等价——SchemaForm 只改录入方式；「源码」切换保留行级 JSON 兜底，U11-11）。
const props = defineProps<{ embedded?: boolean }>();
if (!props.embedded) usePageTitle(() => "连接档案");
const { auth, api, busy, error, trace, operation, success } = usePageOperation();
const client = integrationClient(api);
const rows = ref<ConnectionProfile[]>([]);
const selected = ref("");
const detail = computed(() => rows.value.find((row) => row.profileId === selected.value) ?? null);

// U11：状态筛选（枚举下拉=字典域选项）+ chips 回显（与接入档案面板同构）。
const statusFilter = ref("");
const statusOptions = dictOptions("integration.status");
const filteredRows = computed(() =>
  rows.value.filter((row) => !statusFilter.value || row.status === statusFilter.value),
);
const hasFilter = computed(() => Boolean(statusFilter.value));
function clearFilters() {
  statusFilter.value = "";
}

// —— 创建草稿：结构化字段直绑（对象/数组），不再经 JSON 字符串中转。
// 字段一律 unknown（与旧 parseJson() 返回类型一致——源码模式可回填任意 JSON）。 ——
const draft = reactive({
  profileId: "",
  protocol: "",
  operationAllowlist: [] as unknown,
  endpointPolicy: {} as unknown,
  authScheme: {} as unknown,
  identityPolicy: {} as unknown,
  inputContractRefs: [] as unknown,
  outputContractRefs: [] as unknown,
  allowedUses: [] as unknown,
});

// 字段 Schema（contracts/configuration-profile.md §嵌套结构采纳回写：authScheme.kind
// 枚举/identityPolicy.mode 枚举/endpointPolicy 三列表；不设 required——提交强校验仍在
// 服务端，与旧流程一致，避免客户端新增拦截）。
const AUTH_KINDS = ["NONE", "BEARER", "API_KEY", "OAUTH2_CLIENT_CREDENTIALS", "MTLS", "SIGNED_REQUEST"];
const stringArray = { type: "array", items: { type: "string" } };
const endpointPolicySchema = {
  type: "object",
  properties: {
    hosts: stringArray,
    pathPrefixes: stringArray,
    httpMethods: stringArray,
  },
};
const authSchemeSchema = {
  type: "object",
  properties: {
    kind: { type: "string", enum: AUTH_KINDS },
    headerName: { type: "string" },
  },
};
const identityPolicySchema = {
  type: "object",
  properties: {
    mode: { type: "string", enum: ["PLATFORM_PRINCIPAL", "SERVICE_ACCOUNT"] },
    subjectSource: { type: "string" },
  },
};

const profileIdInput = ref<{ focus: () => void } | null>(null);
function focusDraftForm() {
  profileIdInput.value?.focus();
}

async function load() {
  if (busy.value) return;
  await operation(async () => {
    rows.value = parseConnections(await client.connectionProfiles());
  });
}

async function save() {
  if (busy.value) return;
  await operation(async () => {
    const body = {
      profileId: draft.profileId.trim(),
      protocol: draft.protocol.trim(),
      // 载荷与旧 JSON.parse(textarea) 逐字段一致：对象/数组原样提交（U11-11）。
      operationAllowlist: draft.operationAllowlist,
      endpointPolicy: draft.endpointPolicy,
      authScheme: draft.authScheme,
      identityPolicy: draft.identityPolicy,
      inputContractRefs: draft.inputContractRefs,
      outputContractRefs: draft.outputContractRefs,
      allowedUses: draft.allowedUses,
      requestId: nextRequestId(),
    };
    try {
      await client.createConnectionProfile(body);
    } catch (failure) {
      throw new Error(actionError(failure));
    }
    success("连接档案草稿已创建；批准后才可用于环境绑定");
    draft.profileId = "";
    draft.protocol = "";
    draft.operationAllowlist = [];
    draft.endpointPolicy = {};
    draft.authScheme = {};
    draft.identityPolicy = {};
    draft.inputContractRefs = [];
    draft.outputContractRefs = [];
    draft.allowedUses = [];
    await load();
  });
}

async function transition(profile: ConnectionProfile, action: "approve" | "disable") {
  if (busy.value) return;
  await operation(async () => {
    const body = { expectedRev: profile.currentRev, requestId: nextRequestId() };
    try {
      if (action === "approve") await client.approveConnectionProfile(profile.profileId, body);
      else await client.disableConnectionProfile(profile.profileId, body);
    } catch (failure) {
      throw new Error(actionError(failure));
    }
    success(action === "approve" ? "连接档案已批准" : "连接档案已停用；引用它的配置发布激活时会被拒绝");
    await load();
  });
}

onMounted(load);
</script>

<template>
  <!-- U11：DataPage 四段模型——页头/错误/滚动体在 DataPage 内（D3 配置发布面板同构）；
       发布记录整表装载无服务端分页，total=null 隐藏分页行。 -->
  <DataPage :total="null">
    <template #header>
      <PageHeader v-if="!embedded" title="连接档案" subtitle="连接能力只登记协议、端点策略与认证方式引用；明文凭据不属于配置台。" :busy="busy" @refresh="load" />
    </template>
    <template #error>
      <PageError :error="error" :trace="trace" />
    </template>
    <template #filters>
      <p class="muted filter-note">修订不可变：修改生成新修订，旧修订永久保留；批准后才能被环境绑定与配置发布引用。</p>
      <el-select
        v-model="statusFilter"
        clearable
        placeholder="状态"
        aria-label="连接档案状态筛选"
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
        <section class="panel" aria-label="连接档案列表">
          <TableSkeleton v-if="busy && !rows.length" :rows="4" />
          <EmptyState
            v-else-if="!rows.length"
            variant="create"
            description="没有连接档案。管理员可先创建草稿，再由审批人批准。"
            action-text="创建第一个连接档案"
            @action="focusDraftForm"
          />
          <EmptyState
            v-else-if="!filteredRows.length"
            variant="filtered"
            description="没有匹配的连接档案，请调整状态筛选。"
            @action="clearFilters"
          />
          <article
            v-for="row in filteredRows"
            :key="row.profileId"
            class="card"
            :class="{ selected: selected === row.profileId }"
          >
            <h2>{{ row.profileId }}</h2>
            <p>
              <StatusTag domain="integration.status" :value="row.status" />
              <span class="muted">当前修订 {{ row.currentRev }}</span>
            </p>
            <el-button :disabled="busy" @click="selected = row.profileId">查看修订</el-button>
          </article>
        </section>
        <section v-if="detail" class="panel" aria-label="连接档案修订">
          <h2>{{ detail.profileId }}</h2>
          <p class="muted">最近更新 {{ detail.updatedAt || detail.createdAt }} · 创建者 {{ detail.createdBy || "未知" }}</p>
          <el-table :data="detail.revisions" size="small">
            <el-table-column prop="profileRev" label="修订" width="70" />
            <el-table-column prop="protocol" label="协议" width="120" />
            <el-table-column label="认证方式" min-width="180">
              <template #default="{ row }"><code>{{ JSON.stringify(row.authScheme) }}</code></template>
            </el-table-column>
            <el-table-column label="摘要" width="140">
              <template #default="{ row }"><code>{{ String(row.declarationSha256).slice(0, 12) }}…</code></template>
            </el-table-column>
          </el-table>
          <div v-if="auth.can('admin')" class="actions">
            <el-button type="primary" :disabled="busy || detail.status === 'APPROVED'" @click="transition(detail, 'approve')">批准当前修订</el-button>
            <el-button :disabled="busy || detail.status === 'DISABLED'" @click="transition(detail, 'disable')">停用</el-button>
          </div>
        </section>
        <aside v-else class="panel" aria-label="创建草稿">
          <h2>创建草稿</h2>
          <p class="muted">端点策略、认证方式与允许用途按结构表单填写（可切「源码」直接编辑 JSON）；服务端会拒绝明文密钥字段。</p>
          <el-form label-position="top">
            <el-form-item label="档案 ID">
              <el-input ref="profileIdInput" v-model="draft.profileId" maxlength="64" />
            </el-form-item>
            <el-form-item label="协议"><el-input v-model="draft.protocol" maxlength="32" placeholder="HTTP_JSON" /></el-form-item>
            <el-form-item label="端点策略">
              <SchemaForm v-model="draft.endpointPolicy" :schema="endpointPolicySchema" label="端点策略" root-hint="hosts / pathPrefixes / httpMethods 声明允许的端点范围。" />
            </el-form-item>
            <el-form-item label="认证方式">
              <SchemaForm v-model="draft.authScheme" :schema="authSchemeSchema" label="认证方式" root-hint="kind 选鉴权类别（当前运行支持 NONE/BEARER/API_KEY）；API_KEY 配 headerName。不保存明文凭据。" />
            </el-form-item>
            <el-form-item label="身份策略">
              <SchemaForm v-model="draft.identityPolicy" :schema="identityPolicySchema" label="身份策略" root-hint="mode 选 PLATFORM_PRINCIPAL 或 SERVICE_ACCOUNT。" />
            </el-form-item>
            <el-form-item label="操作白名单">
              <SchemaForm v-model="draft.operationAllowlist" :schema="stringArray" label="操作白名单" root-hint="允许调用的操作标识列表。" />
            </el-form-item>
            <el-form-item label="允许用途">
              <SchemaForm v-model="draft.allowedUses" :schema="stringArray" label="允许用途" root-hint="声明允许的用途子集；执行时按授权交集校验。" />
            </el-form-item>
            <el-form-item label="输入契约引用">
              <SchemaForm v-model="draft.inputContractRefs" :schema="{ type: 'array' }" label="输入契约引用" />
            </el-form-item>
            <el-form-item label="输出契约引用">
              <SchemaForm v-model="draft.outputContractRefs" :schema="{ type: 'array' }" label="输出契约引用" />
            </el-form-item>
            <el-button type="primary" :disabled="busy" @click="save">保存草稿</el-button>
          </el-form>
        </aside>
      </div>
    </div>
  </DataPage>
</template>

<style scoped>
/* U11：DataPage 四段模型——主体挂 .page-scroll（非表格内容既有模式）；动效 token
   用于卡片 hover 过渡（--motion-fast + --motion-ease，reduced-motion 全局开关兜底）。 */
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
