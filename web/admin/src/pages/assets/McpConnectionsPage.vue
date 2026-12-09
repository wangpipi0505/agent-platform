<script setup lang="ts">
import { reactive, ref } from "vue";
import { ElMessage } from "element-plus";
import DataPage from "../../../../shared/components/DataPage.vue";
import EmptyState from "../../../../shared/components/EmptyState.vue";
import ErrorBanner from "../../../../shared/components/ErrorBanner.vue";
import { confirmDanger } from "../../../../shared/components/DangerConfirm";
import PageHeader from "../../PageHeader.vue";
import { usePageTitle } from "../../usePageOperation";
import { useLiveList } from "../../../../shared/hooks/useLiveList";
import {
  createMcpConnection, discoverMcpTools, getMcpConnection, listMcpConnections, listMcpTools,
  reviewMcpTools, testMcpConnection, updateMcpConnection,
  type McpConnection, type McpFailureCategory, type McpTool, type McpTransport, type McpStatus,
} from "../../../../shared/api-mcp";

usePageTitle(() => "MCP 连接");

const { rows, loading: busy, error, refresh: reload } = useLiveList<McpConnection>(async () => listMcpConnections());

const FAILURE_LABEL: Record<McpFailureCategory, string> = {
  AUTH_FAILED: "鉴权失败", TIMEOUT: "连接超时", PROTOCOL_ERROR: "协议响应无效", UNREACHABLE: "端点不可达",
};
const stateLabel: Record<McpStatus, string> = { DRAFT: "草稿", ACTIVE: "已启用", DISABLED: "已停用" };
const transportLabel = (t: McpTransport) => ({ STREAMABLE_HTTP: "Streamable HTTP", SSE_LEGACY: "旧版 SSE" })[t];
const failureText = (category: unknown) => FAILURE_LABEL[category as McpFailureCategory] ?? String(category ?? "未知原因");
const lastTestText = (row: McpConnection) => {
  if (!row.lastTest) return "未测试";
  return row.lastTest.ok || row.lastTest.result === "OK" ? "通过" : failureText(row.lastTest.category);
};

const testing = reactive(new Set<string>());
async function testConnection(row: McpConnection) {
  testing.add(row.id);
  const done = await testMcpConnection(row.id);
  testing.delete(row.id);
  if ("error" in done) ElMessage.error(done.userMessage ?? "连接测试失败");
  else if (done.discarded) ElMessage.warning("连接已更新，请重新测试");
  else if (done.ok || done.result === "OK") ElMessage.success(`连通正常 · ${done.protocolVersion ?? "MCP"} · ${done.toolCount ?? 0} 项工具`);
  else ElMessage.error(`连通失败 · ${failureText(done.category)}`);
  void reload();
}

const discovering = reactive(new Set<string>());
async function discover(row: McpConnection) {
  discovering.add(row.id);
  const receipt = await discoverMcpTools(row.id);
  discovering.delete(row.id);
  if ("error" in receipt) ElMessage.error(receipt.userMessage ?? "发现失败");
  else if (receipt.status === "FAILED")
    ElMessage.error(`批次 ${receipt.batchNo} 失败 · ${failureText(receipt.category)}。已保留可用目录。`);
  else if (receipt.status === "RUNNING") ElMessage.info(`发现批次 ${receipt.batchNo} 进行中`);
  else {
    ElMessage.success(`批次 ${receipt.batchNo} 完成 · 新增 ${receipt.changes?.added?.length ?? 0} · 变更 ${receipt.changes?.changed?.length ?? 0} · 移除 ${receipt.changes?.removed?.length ?? 0}`);
    await openDiff(row);
  }
  void reload();
}

const diffOpen = ref(false);
const diffConnection = ref<McpConnection | null>(null);
const diffTools = ref<McpTool[]>([]);
const diffResult = ref<{ added: string[]; changed: string[]; removed: string[] } | null>(null);
const catalogRef = ref<{ revision: number; batchNo: number } | null>(null);
const CHANGE_LABEL: Record<string, string> = { ADDED: "新增", CHANGED: "变更" };
async function openDiff(row: McpConnection) {
  const result = await listMcpTools(row.id, { diff: true });
  if ("error" in result) {
    ElMessage.error(result.userMessage ?? "目录读取失败，请刷新");
    return;
  }
  diffConnection.value = row;
  catalogRef.value = result.catalogBatchNo ? { revision: result.revision, batchNo: result.catalogBatchNo } : null;
  diffResult.value = result.diff ?? null;
  diffTools.value = result.tools.map((tool: McpTool) => ({
    ...tool,
    changeType: diffResult.value?.added.includes(tool.toolName) ? "ADDED"
      : diffResult.value?.changed.includes(tool.toolName) ? "CHANGED" : undefined,
  }));
  diffOpen.value = true;
}

const reviewing = ref("");
async function reviewTool(tool: McpTool) {
  const target = diffConnection.value;
  if (!target || !catalogRef.value || reviewing.value) return;
  reviewing.value = tool.toolName;
  try {
    const done = await reviewMcpTools(target.id, { toolName: tool.toolName, schemaDigest: tool.schemaDigest, ...catalogRef.value });
    if ("error" in done) {
      ElMessage.error(done.userMessage ?? "审核失败");
      return;
    }
    ElMessage.success(`已生成技能草稿 ${done.skillDraftRef}`);
    await openDiff(target);
  } finally {
    reviewing.value = "";
  }
}

function blankForm() {
  return { id: "", code: "", name: "", endpoint: "", endpointProfileRef: "", secretRef: "",
    timeoutMs: 30000, transport: "STREAMABLE_HTTP" as McpTransport, status: "DRAFT" as McpStatus,
    originalStatus: "DRAFT" as McpStatus, expectedRevision: 0 };
}
function validForm(form: ReturnType<typeof blankForm>) {
  return Boolean(form.name.trim() && (Boolean(form.endpoint.trim()) !== Boolean(form.endpointProfileRef.trim())));
}
function input(form: ReturnType<typeof blankForm>) {
  return {
    name: form.name.trim(), endpoint: form.endpoint.trim(), endpointProfileRef: form.endpointProfileRef.trim(),
    secretRef: form.secretRef.trim() || undefined, timeoutMs: form.timeoutMs, transport: form.transport,
  };
}

const editOpen = ref(false);
const editForm = ref(blankForm());
const editSaving = ref(false);
async function openEdit(row: McpConnection) {
  const latest = await getMcpConnection(row.id);
  if ("error" in latest) {
    ElMessage.error(latest.userMessage ?? "无法读取连接");
    return;
  }
  editForm.value = { ...blankForm(), id: latest.id, name: latest.name, endpoint: latest.endpoint,
    endpointProfileRef: latest.endpointProfileRef ?? "", transport: latest.transport,
    status: latest.status ?? "DRAFT", originalStatus: latest.status ?? "DRAFT",
    timeoutMs: latest.timeoutMs ?? 30000, expectedRevision: latest.revision };
  editOpen.value = true;
}
async function saveEdit() {
  const form = editForm.value;
  if (!validForm(form)) return ElMessage.error("请填写名称，并填写一个端点地址或批准档案引用");
  if (form.originalStatus !== "DISABLED" && form.status === "DISABLED" && !(await confirmDanger({
    title: "停用 MCP 连接", message: "停用后，已发布的技能也会拒绝通过该连接发起新调用。", confirmText: "确认停用",
  }))) return;
  editSaving.value = true;
  const done = await updateMcpConnection(form.id, { ...input(form), expectedRevision: form.expectedRevision, status: form.status });
  editSaving.value = false;
  if ("error" in done) return ElMessage.error(done.userMessage ?? "保存失败，请刷新连接配置");
  ElMessage.success(`已保存 · 修订 ${done.revision}`);
  editOpen.value = false;
  void reload();
}

const createOpen = ref(false);
const createForm = ref(blankForm());
const createSaving = ref(false);
async function saveCreate() {
  const form = createForm.value;
  if (!validForm(form) || !/^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(form.code.trim()))
    return ElMessage.error("请填写有效的连接编码、名称和一个端点");
  createSaving.value = true;
  const done = await createMcpConnection({ ...input(form), code: form.code.trim() });
  createSaving.value = false;
  if ("error" in done) return ElMessage.error(done.userMessage ?? "登记失败");
  ElMessage.success("连接档案已登记");
  createOpen.value = false;
  createForm.value = blankForm();
  void reload();
}
</script>

<template>
  <DataPage :total="null">
    <template #header>
      <PageHeader
        title="MCP 连接"
        subtitle="登记远端服务，发现工具并审核生成可发布的技能草稿。"
        :busy="busy"
        @refresh="reload"
      >
        <template #actions>
          <el-button type="primary" @click="createOpen = true">登记连接</el-button>
        </template>
      </PageHeader>
    </template>
    <template #error>
      <ErrorBanner :error="error" />
    </template>
    <div class="page-scroll">
      <el-skeleton v-if="busy && !rows.length" :rows="5" animated />
      <el-table v-else :data="rows" stripe height="100%">
        <el-table-column label="连接" min-width="170">
          <template #default="{ row }">
            <span>{{ row.name }}</span>
            <span class="mono muted"> {{ row.id }}</span>
          </template>
        </el-table-column>
        <el-table-column label="端点" min-width="210" show-overflow-tooltip>
          <template #default="{ row }">{{ row.endpointProfileRef || row.endpoint }}</template>
        </el-table-column>
        <el-table-column label="传输" width="145">
          <template #default="{ row }">{{ transportLabel(row.transport) }}</template>
        </el-table-column>
        <el-table-column prop="revision" label="修订号" width="80" />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <span :class="['status', row.status]">{{
              stateLabel[row.status as McpStatus]
            }}</span>
          </template>
        </el-table-column>
        <el-table-column label="目录版本" width="90">
          <template #default="{ row }">
            <span v-if="row.catalogBatchNo" class="mono">b{{ row.catalogBatchNo }}</span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="最近测试" min-width="140">
          <template #default="{ row }">{{ lastTestText(row) }}</template>
        </el-table-column>
        <el-table-column label="最近发现" min-width="145">
          <template #default="{ row }">
            <span v-if="row.lastDiscovery?.status === 'FAILED'">批次 {{ row.lastDiscovery.batchNo }} · {{ failureText(row.lastDiscovery.category) }}</span>
            <span v-else-if="row.lastDiscovery?.status === 'RUNNING'">批次 {{ row.lastDiscovery.batchNo }} · 进行中</span>
            <span v-else-if="row.lastDiscovery?.status === 'SUCCEEDED'">批次 {{ row.lastDiscovery.batchNo }} · 完成</span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" fixed="right" width="270">
          <template #default="{ row }">
            <el-button text type="primary" :disabled="row.status === 'DISABLED' || testing.has(row.id)" @click="testConnection(row)">连通测试</el-button>
            <el-button text type="primary" :disabled="row.status === 'DISABLED' || discovering.has(row.id)" @click="discover(row)">发现</el-button>
            <el-button text @click="openDiff(row)">快照差异</el-button>
            <el-button text @click="openEdit(row)">编辑</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState
            :variant="error ? 'error' : 'create'"
            :description="error ? error : '暂无 MCP 连接；登记后可测试与发现工具。'"
            :action-text="error ? '刷新重试' : '登记连接'"
            @action="error ? reload() : (createOpen = true)"
          />
        </template>
      </el-table>
    </div>

    <!-- 快照差异：ADDED/CHANGED/REMOVED + 审核生成技能草稿 -->
    <el-dialog
      :model-value="diffOpen"
      :title="`快照差异：${diffConnection?.name ?? ''}（目录版本 b${catalogRef?.batchNo ?? '—'}）`"
      width="min(760px, 96vw)"
      @update:model-value="diffOpen = false"
    >
      <div v-if="diffResult" class="diff-summary">
        <el-tag type="success" effect="plain">新增 {{ diffResult.added.length }}</el-tag>
        <el-tag type="warning" effect="plain">变更 {{ diffResult.changed.length }}</el-tag>
        <el-tag type="danger" effect="plain">移除 {{ diffResult.removed.length }}</el-tag>
      </div>
      <p v-if="diffResult?.removed.length" class="muted">移除工具 {{ diffResult.removed.join("、") }}</p>
      <el-table :data="diffTools" size="small" max-height="390">
        <el-table-column type="expand" width="44">
          <template #default="{ row }">
            <div class="schema-view">
              <strong>输入 Schema</strong>
              <pre>{{ JSON.stringify(row.inputSchema, null, 2) }}</pre>
              <strong>输出 Schema</strong>
              <pre v-if="row.outputSchema">{{ JSON.stringify(row.outputSchema, null, 2) }}</pre>
              <p v-else class="muted">远端未声明独立的输出 Schema。</p>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="toolName" label="工具" min-width="150">
          <template #default="{ row }"><span class="mono">{{ row.toolName }}</span></template>
        </el-table-column>
        <el-table-column label="差异" width="90">
          <template #default="{ row }">
            <el-tag
              v-if="row.changeType"
              :type="row.changeType === 'ADDED' ? 'success' : row.changeType === 'CHANGED' ? 'warning' : 'danger'"
              size="small"
            >{{ CHANGE_LABEL[row.changeType] }}</el-tag>
            <span v-else class="muted">无变化</span>
          </template>
        </el-table-column>
        <el-table-column label="审核" width="180">
          <template #default="{ row }">
            <el-button v-if="!row.skillDraftRef" :disabled="!catalogRef || Boolean(reviewing) || diffConnection?.status === 'DISABLED'" text type="primary" @click="reviewTool(row)">
              生成技能草稿
            </el-button>
            <router-link v-else class="mono draft-ref" :to="{ name: 'skill-detail', params: { code: row.skillDraftRef.split('@')[0] } }">
              {{ row.skillDraftRef }}
            </router-link>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>

    <!-- 配置编辑：revision+1 -->
    <el-dialog v-model="editOpen" title="编辑连接" width="min(560px, 96vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="名称">
          <el-input v-model="editForm.name" />
        </el-form-item>
        <el-form-item label="档案状态">
          <el-select v-model="editForm.status">
            <el-option value="DRAFT" label="草稿" />
            <el-option value="ACTIVE" label="启用" />
            <el-option value="DISABLED" label="停用" />
          </el-select>
        </el-form-item>
        <el-form-item label="端点地址">
          <el-input v-model="editForm.endpoint" placeholder="https://service.example/mcp" />
        </el-form-item>
        <el-form-item label="批准档案引用">
          <el-input v-model="editForm.endpointProfileRef" placeholder="与端点地址二选一，例如 mcp-service@2" />
        </el-form-item>
        <el-form-item label="凭据引用">
          <el-input v-model="editForm.secretRef" placeholder="选填，使用已登记的引用" />
        </el-form-item>
        <el-form-item label="超时（毫秒）">
          <el-input-number v-model="editForm.timeoutMs" :min="1" :max="600000" />
        </el-form-item>
        <el-form-item label="传输">
          <el-select v-model="editForm.transport" style="width: 12rem">
            <el-option value="STREAMABLE_HTTP" label="Streamable HTTP" />
            <el-option value="SSE_LEGACY" label="旧版 SSE" />
          </el-select>
        </el-form-item>
      </el-form>
      <footer class="dialog-actions">
        <el-button :disabled="editSaving" type="primary" @click="saveEdit">保存</el-button>
      </footer>
    </el-dialog>

    <!-- 登记连接 -->
    <el-dialog v-model="createOpen" title="登记 MCP 连接" width="min(560px, 96vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="连接编码">
          <el-input v-model="createForm.code" maxlength="64" />
        </el-form-item>
        <el-form-item label="名称">
          <el-input v-model="createForm.name" />
        </el-form-item>
        <el-form-item label="端点地址">
          <el-input v-model="createForm.endpoint" placeholder="https://service.example/mcp" />
        </el-form-item>
        <el-form-item label="批准档案引用">
          <el-input v-model="createForm.endpointProfileRef" placeholder="与端点地址二选一，例如 mcp-service@2" />
        </el-form-item>
        <el-form-item label="凭据引用">
          <el-input v-model="createForm.secretRef" placeholder="选填，使用已登记的引用" />
        </el-form-item>
        <el-form-item label="超时（毫秒）">
          <el-input-number v-model="createForm.timeoutMs" :min="1" :max="600000" />
        </el-form-item>
        <el-form-item label="传输">
          <el-select v-model="createForm.transport" style="width: 12rem">
            <el-option value="STREAMABLE_HTTP" label="Streamable HTTP" />
            <el-option value="SSE_LEGACY" label="旧版 SSE" />
          </el-select>
        </el-form-item>
      </el-form>
      <footer class="dialog-actions">
        <el-button :disabled="createSaving" type="primary" @click="saveCreate">登记</el-button>
      </footer>
    </el-dialog>
  </DataPage>
</template>

<style scoped>
.page-scroll {
  height: 100%;
  overflow-y: auto;
}
.mono {
  font-family: var(--font-mono, monospace);
}
.muted {
  color: var(--muted);
  font-size: var(--text-meta);
}
.diff-summary {
  display: flex;
  gap: var(--sp-2);
  margin-bottom: var(--sp-2);
}
.schema-view {
  padding: var(--sp-3);
}
.schema-view pre {
  max-height: 12rem;
  overflow: auto;
}
.draft-ref {
  color: var(--st-ok-text);
  font-size: var(--text-meta);
}
.dialog-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: var(--sp-3);
}
</style>
