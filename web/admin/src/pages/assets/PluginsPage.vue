<script setup lang="ts">
import { computed, onUnmounted, reactive, ref } from "vue";
import { ElMessage } from "element-plus";
import DataPage from "../../../../shared/components/DataPage.vue";
import EmptyState from "../../../../shared/components/EmptyState.vue";
import ErrorBanner from "../../../../shared/components/ErrorBanner.vue";
import { confirmDanger } from "../../../../shared/components/DangerConfirm";
import PageHeader from "../../PageHeader.vue";
import { usePageTitle } from "../../usePageOperation";
import { useLiveList } from "../../../../shared/hooks/useLiveList";
import {
  addPluginGrant, createPluginSource, listPluginGrants, listPluginSources, listPlugins, pollDiscovery,
  removePluginGrant, setPluginEnabled, setPluginSourceEnabled, triggerDiscovery,
  type DiscoveryStatus, type MockDiscovery, type MockPlugin, type MockPluginSource, type PluginGrant,
} from "../../../../shared/api-plugins";

// F3-3（台账 §7.5 / 前端稿 §3.1 集成与治理·插件与来源）：资产管理页——插件。
// 来源/插件/版本/授权列表 + 启用停用（disable 必填 reason，停用拦截后续调用）+
// 发现触发（202 {discoveryId,status:'QUEUED'} → 轮询 QUEUED/RUNNING/SUCCEEDED/FAILED；
// 失败返回可展示 error 且保留上一次成功目录，成功合入 changes:{added,changed,removed}）。
// 数据面（M5-2 切真实 API）：shared/api-plugins——/admin/plugin-sources 与
// /admin/plugins（经网关，发现触发/轮询/授权真实端点）。
usePageTitle(() => "插件管理");

const { rows, loading: busy, error, refresh: reload } = useLiveList<MockPlugin>(async () => listPlugins());
const sources = ref<MockPluginSource[]>([]);
const sourceError = ref("");
async function loadSources() {
  try {
    sources.value = await listPluginSources();
    sourceError.value = "";
  } catch (failure) {
    sourceError.value = failure instanceof Error ? failure.message : "读取插件来源失败";
  }
}
void loadSources();
const sourceName = (sourceId: string) =>
  sources.value.find((s) => s.id === sourceId)?.name ?? sourceId;
const statusCount = (status: MockPlugin["status"]) =>
  rows.value.filter((p) => p.status === status).length;

// —— 发现状态机（A13-1：插件失败与成功两分支；失败保留上一次目录）——
const POLL_MS = 600;
const discoveries = reactive(new Map<string, MockDiscovery>());
const pollingTimers = new Map<string, ReturnType<typeof setInterval>>();
onUnmounted(() => pollingTimers.forEach((t) => clearInterval(t)));
const DISCOVERY_LABEL: Record<DiscoveryStatus, string> = {
  QUEUED: "已排队", RUNNING: "发现中", SUCCEEDED: "成功", FAILED: "失败",
};
function stopPolling(sourceId: string) {
  const timer = pollingTimers.get(sourceId);
  if (timer) {
    clearInterval(timer);
    pollingTimers.delete(sourceId);
  }
}
function startPolling(sourceId: string, discoveryId: string) {
  stopPolling(sourceId);
  const timer = setInterval(async () => {
    const done = await pollDiscovery(sourceId, discoveryId);
    if ("httpStatus" in done) {
      stopPolling(sourceId);
      ElMessage.error("发现任务查询失败，请刷新");
      return;
    }
    discoveries.set(discoveryId, done);
    if (done.status === "SUCCEEDED") {
      stopPolling(sourceId);
      const changes = done.changes!;
      ElMessage.success(
        `发现完成：新增 ${changes.added.length}、变更 ${changes.changed.length}、移除 ${changes.removed.length}`,
      );
      await Promise.all([reload(), loadSources()]);
    } else if (done.status === "FAILED") {
      // 失败：展示 error:{code,message}；目录不动（失败保留上一次成功目录）。
      stopPolling(sourceId);
      ElMessage.error(`发现失败：${done.error?.code}——${done.error?.message}`);
      await Promise.all([reload(), loadSources()]);
    }
  }, POLL_MS);
  pollingTimers.set(sourceId, timer);
}
async function discover(source: MockPluginSource) {
  const accepted = await triggerDiscovery(source.id);
  if ("error" in accepted) {
    ElMessage.error(accepted.userMessage ?? "触发发现失败");
    return;
  }
  ElMessage.info(`发现已受理（202）：${accepted.discoveryId} 已排队`);
  discoveries.set(accepted.discoveryId, {
    discoveryId: accepted.discoveryId, sourceId: source.id, status: "QUEUED",
    batchNo: accepted.batchNo,
    startedAt: new Date().toISOString(),
  });
  startPolling(source.id, accepted.discoveryId);
}
const discoveryOfSource = (sourceId: string) =>
  [...discoveries.values()].filter((d) => d.sourceId === sourceId).at(-1) ?? null;

// —— 启用/停用（disable 必填 reason）——
const disableOpen = ref(false);
const disableForm = ref({ versionId: "", sourceId: "", plugin: "", reason: "" });
const disableSaving = ref(false);
function openDisable(row: MockPlugin) {
  disableForm.value = { versionId: row.versionId, sourceId: "", plugin: `${row.name} ${row.version}`, reason: "" };
  disableOpen.value = true;
}
async function toggleSource(row: MockPluginSource) {
  if (row.status === "ACTIVE") {
    disableForm.value = { versionId: "", sourceId: row.id, plugin: row.name, reason: "" };
    disableOpen.value = true;
    return;
  }
  const result = await setPluginSourceEnabled(row.id, true);
  if ("error" in result) ElMessage.error(String(result.userMessage ?? "启用来源失败"));
  else await loadSources();
}
async function confirmDisable() {
  if (!disableForm.value.reason.trim()) {
    ElMessage.error("停用必须填写原因（reason）");
    return;
  }
  disableSaving.value = true;
  const { versionId, sourceId, reason } = disableForm.value;
  const done = sourceId ? await setPluginSourceEnabled(sourceId, false, reason)
    : await setPluginEnabled(versionId, false, reason);
  disableSaving.value = false;
  if ("error" in done) {
    ElMessage.error(String(done.userMessage ?? "停用失败"));
    return;
  }
  ElMessage.success("已停用：拦截后续调用");
  disableOpen.value = false;
  await Promise.all([reload(), loadSources()]);
}
async function enable(row: MockPlugin) {
  const { confirmationDiscoveryId: discoveryId, manifestDigest, sourceId } = row;
  if (!discoveryId || !manifestDigest || !sourceId) {
    ElMessage.error("缺少这版插件的发现差异，无法启用");
    return;
  }
  const discovery = await pollDiscovery(sourceId, discoveryId);
  if ("httpStatus" in discovery || discovery.status !== "SUCCEEDED") {
    ElMessage.error("读取这版插件的发现差异失败");
    return;
  }
  const change = [...(discovery.changes?.added ?? []), ...(discovery.changes?.changed ?? [])]
    .find((entry) => String(entry.versionId) === row.versionId);
  if (!change) return void ElMessage.error("发现差异未包含这版插件");
  if (!(await confirmDanger({
    title: "确认发现差异并启用",
    message: `${change.plugin} ${change.previousVersion ? `${change.previousVersion} → ` : ""}${change.version}\n能力：${row.capabilities.join("、") || "无"}\n清单摘要：${manifestDigest}`,
    confirmText: "确认启用",
  }))) return;
  const done = await setPluginEnabled(row.versionId, true, undefined, { discoveryId, manifestDigest });
  if ("error" in done) {
    ElMessage.error(done.userMessage ?? "启用失败");
    return;
  }
  ElMessage.success("已启用");
  void reload();
}

// —— 授权/撤权 ——
const grantsOpen = ref(false);
const grantsPlugin = ref<MockPlugin | null>(null);
const grantRows = ref<PluginGrant[]>([]);
const grantPage = ref(1);
const grantTotal = ref(0);
const grantForm = ref({ granteeType: "WORKSPACE" as PluginGrant["granteeType"], granteeCode: "", capabilities: "" });
async function loadGrants(page = grantPage.value) {
  if (!grantsPlugin.value) return;
  const done = await listPluginGrants(grantsPlugin.value.versionId, undefined, page);
  if ("error" in done) return void ElMessage.error(done.userMessage);
  grantRows.value = done.items;
  grantTotal.value = done.total;
}
function openGrants(row: MockPlugin) {
  grantsPlugin.value = row;
  grantRows.value = [];
  grantPage.value = 1;
  grantForm.value = { granteeType: "WORKSPACE", granteeCode: "", capabilities: "" };
  grantsOpen.value = true;
  void loadGrants();
}
async function addGrant() {
  if (!grantsPlugin.value) return;
  const capabilities = grantForm.value.capabilities.split(/[,，、]/).map((s) => s.trim()).filter(Boolean);
  if (!grantForm.value.granteeCode.trim() || !capabilities.length) {
    ElMessage.error("被授权对象与能力清单必填");
    return;
  }
  const done = await addPluginGrant(grantsPlugin.value.versionId, {
    granteeType: grantForm.value.granteeType, granteeCode: grantForm.value.granteeCode, capabilities,
  });
  if ("error" in done) {
    ElMessage.error(done.userMessage ?? "授权失败");
    return;
  }
  grantForm.value = { granteeType: grantForm.value.granteeType, granteeCode: "", capabilities: "" };
  ElMessage.success("已授权（撤权下次解析生效）");
  await loadGrants();
}
async function revokeGrant(grantId: string) {
  if (!(await confirmDanger({
    title: "撤销授权",
    message: "撤销该授权？撤权在下次能力解析时生效。",
    confirmText: "撤销授权",
  })))
    return;
  const done = await removePluginGrant(grantId);
  if ("error" in done) {
    ElMessage.error("授权不存在，请刷新");
    return;
  }
  ElMessage.success("已撤销授权");
  await loadGrants();
}

// —— 登记来源 ——
const sourceOpen = ref(false);
const sourceForm = ref({ code: "", name: "", type: "REGISTRY", url: "", secretRef: "" });
const sourceSaving = ref(false);
async function saveSource() {
  if (!sourceForm.value.code.trim() || !sourceForm.value.name.trim() || !sourceForm.value.url.trim()) {
    ElMessage.error("编码、名称和来源位置必填");
    return;
  }
  sourceSaving.value = true;
  const done = await createPluginSource(sourceForm.value);
  sourceSaving.value = false;
  if ("error" in done) {
    ElMessage.error(done.userMessage ?? "登记失败");
    return;
  }
  ElMessage.success("来源已登记");
  sourceOpen.value = false;
  await loadSources();
}

const filteredCount = computed(() => rows.value.length);
const PLUGIN_LABEL: Record<MockPlugin["status"], string> = {
  DISCOVERED: "待启用", ENABLED: "启用", DISABLED: "停用", REVOKED: "撤销",
};
</script>

<template>
  <DataPage :total="null">
    <template #header>
      <PageHeader
        title="插件管理"
        subtitle="来源登记、发现（QUEUED/RUNNING/SUCCEEDED/FAILED）与版本/授权管理；失败保留上一次目录（真实端点 /admin/plugins）。"
        :busy="busy"
        @refresh="reload"
      >
        <template #actions>
          <el-button type="primary" @click="sourceOpen = true">登记来源</el-button>
        </template>
      </PageHeader>
    </template>
    <template #error>
      <ErrorBanner :error="error" />
    </template>
    <template #filters>
      <div class="pipeline">
        <el-check-tag :checked="false" @change="reload()">插件 {{ filteredCount }}（启用 {{ statusCount("ENABLED") }} / 停用 {{ statusCount("DISABLED") }}）</el-check-tag>
      </div>
    </template>
    <div class="page-scroll">
      <!-- 来源与发现 -->
      <section class="panel" data-test="sources-panel">
        <header class="panel-title">插件来源与发现</header>
        <ErrorBanner :error="sourceError" />
        <el-table :data="sources" size="small">
          <el-table-column prop="name" label="来源" min-width="140" />
          <el-table-column prop="type" label="类型" width="130" />
          <el-table-column prop="url" label="地址" min-width="220" show-overflow-tooltip />
          <el-table-column label="状态" width="90">
            <template #default="{ row }">{{ row.status === "ACTIVE" ? "启用" : "停用" }}</template>
          </el-table-column>
          <el-table-column label="最近发现" min-width="180">
            <template #default="{ row }">
              <span v-if="discoveryOfSource(row.id)" :class="['discovery', `is-${discoveryOfSource(row.id)!.status}`]">
                {{ DISCOVERY_LABEL[discoveryOfSource(row.id)!.status] }}（批次 {{ discoveryOfSource(row.id)!.batchNo }}）
              </span>
              <span v-else-if="row.lastDiscoveryAt" class="muted mono">{{ row.lastDiscoveryAt }}</span>
              <span v-else class="muted">尚未发现</span>
              <div v-if="discoveryOfSource(row.id)?.error" class="muted">
                {{ discoveryOfSource(row.id)?.error?.message }}
              </div>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="220">
            <template #default="{ row }">
              <el-button text type="primary" :disabled="row.status !== 'ACTIVE' || discoveryOfSource(row.id)?.status === 'QUEUED' || discoveryOfSource(row.id)?.status === 'RUNNING'"
                @click="discover(row)">触发发现</el-button>
              <el-button text :type="row.status === 'ACTIVE' ? 'danger' : 'primary'" @click="toggleSource(row)">
                {{ row.status === "ACTIVE" ? "停用来源" : "启用来源" }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </section>

      <!-- 插件/版本/授权 -->
      <section class="panel" data-test="plugins-panel">
        <header class="panel-title">插件版本与授权</header>
        <el-skeleton v-if="busy && !rows.length" :rows="4" animated />
        <el-table v-else :data="rows" size="small">
          <el-table-column label="来源" width="140">
            <template #default="{ row }">{{ sourceName(row.sourceId) }}</template>
          </el-table-column>
          <el-table-column label="插件" min-width="160">
            <template #default="{ row }">
              <span>{{ row.name }}</span>
              <span class="mono muted"> {{ row.pluginCode }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="version" label="版本" width="90" />
          <el-table-column label="能力" min-width="180">
            <template #default="{ row }">
              <el-tag v-for="cap in row.capabilities" :key="cap" size="small" effect="plain" class="tag-gap">{{ cap }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <span :class="['status', row.status]">{{ PLUGIN_LABEL[row.status as MockPlugin["status"]] }}</span>
            </template>
          </el-table-column>
          <el-table-column label="停用原因" min-width="140">
            <template #default="{ row }">
              <span v-if="row.disableReason" class="muted">{{ row.disableReason }}</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" fixed="right" width="190">
            <template #default="{ row }">
              <el-button v-if="row.status === 'ENABLED'" text type="danger" @click="openDisable(row)">停用</el-button>
              <el-button v-else-if="row.status !== 'REVOKED'" text type="primary" @click="enable(row)">查看差异并启用</el-button>
              <el-button text @click="openGrants(row)">授权管理</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState
              :variant="error ? 'error' : 'create'"
              :description="error ? error : '暂无插件；触发来源发现后目录将展示。'"
              :action-text="error ? '刷新重试' : '登记来源'"
              @action="error ? reload() : (sourceOpen = true)"
            />
          </template>
        </el-table>
      </section>
    </div>

    <!-- 停用：reason 必填 -->
    <el-dialog v-model="disableOpen" :title="disableForm.sourceId ? '停用插件来源' : '停用插件'" width="min(520px, 96vw)" destroy-on-close>
      <p>停用 <strong>{{ disableForm.plugin }}</strong>？停用后拦截后续调用。</p>
      <el-input v-model="disableForm.reason" placeholder="停用原因（必填）" />
      <footer class="dialog-actions">
        <el-button :disabled="disableSaving" type="danger" @click="confirmDisable">确认停用</el-button>
      </footer>
    </el-dialog>

    <!-- 授权管理 -->
    <el-dialog v-model="grantsOpen" :title="`授权管理：${grantsPlugin?.name ?? ''}`" width="min(680px, 96vw)" destroy-on-close>
      <el-table v-if="grantsPlugin" :data="grantRows" size="small">
        <el-table-column prop="granteeType" label="类型" width="120" />
        <el-table-column prop="granteeCode" label="被授权对象" min-width="140" />
        <el-table-column label="能力" min-width="180">
          <template #default="{ row }">{{ row.capabilities.join("、") }}</template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">{{ row.status === 'GRANTED' ? '已授权' : '已撤销' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button v-if="row.status === 'GRANTED'" text type="danger" @click="revokeGrant(row.grantId)">撤权</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination v-if="grantTotal > 20" v-model:current-page="grantPage" :page-size="20"
        :total="grantTotal" layout="prev,pager,next" @current-change="loadGrants" />
      <el-divider />
      <el-form label-position="top">
        <el-form-item label="被授权对象">
          <el-select v-model="grantForm.granteeType" style="width: 10rem">
            <el-option value="WORKSPACE" label="WORKSPACE" />
            <el-option value="TENANT" label="TENANT" />
          </el-select>
          <el-input v-model="grantForm.granteeCode" placeholder="编码，如 recon-assistant" class="grant-input" />
        </el-form-item>
        <el-form-item label="能力清单（逗号/顿号分隔）">
          <el-input v-model="grantForm.capabilities" placeholder="SKILL:detect-a,SKILL:detect-b" />
        </el-form-item>
      </el-form>
      <footer class="dialog-actions">
        <el-button type="primary" @click="addGrant">新增授权</el-button>
      </footer>
    </el-dialog>

    <!-- 登记来源 -->
    <el-dialog v-model="sourceOpen" title="登记插件来源" width="min(560px, 96vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="编码"><el-input v-model="sourceForm.code" /></el-form-item>
        <el-form-item label="名称">
          <el-input v-model="sourceForm.name" />
        </el-form-item>
        <el-form-item label="类型">
          <el-select v-model="sourceForm.type" style="width: 14rem">
            <el-option value="REGISTRY" label="REGISTRY" />
            <el-option value="GIT" label="GIT" />
            <el-option value="DIRECTORY" label="DIRECTORY" />
            <el-option value="CAPABILITY_PACKAGE" label="CAPABILITY_PACKAGE" />
          </el-select>
        </el-form-item>
        <el-form-item label="来源位置">
          <el-input v-model="sourceForm.url" :placeholder="sourceForm.type === 'CAPABILITY_PACKAGE' ? 'packageId@packageVersion' : sourceForm.type === 'GIT' ? '批准仓库路径#完整提交摘要' : '部署已批准的位置'" />
        </el-form-item>
        <el-form-item v-if="sourceForm.type === 'REGISTRY'" label="凭据引用（可选）">
          <el-input v-model="sourceForm.secretRef" placeholder="env:AGENT_SECRET_… 或 vault:…" />
        </el-form-item>
      </el-form>
      <footer class="dialog-actions">
        <el-button :disabled="sourceSaving" type="primary" @click="saveSource">登记</el-button>
      </footer>
    </el-dialog>
  </DataPage>
</template>

<style scoped>
.page-scroll {
  height: 100%;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: var(--sp-3);
}
.panel {
  border: 1px solid color-mix(in srgb, var(--muted) 30%, transparent);
  border-radius: var(--radius);
  background: var(--surface-2);
  padding: var(--sp-3);
}
.panel-title {
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: var(--sp-2);
  font-size: var(--text-meta);
}
.pipeline {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-2);
  align-items: center;
}
.mono {
  font-family: var(--font-mono, monospace);
}
.muted {
  color: var(--muted);
  font-size: var(--text-meta);
}
.tag-gap {
  margin-right: var(--sp-1);
}
.discovery.is-QUEUED,
.discovery.is-RUNNING {
  color: var(--st-run-text);
}
.discovery.is-SUCCEEDED {
  color: var(--st-ok-text);
}
.discovery.is-FAILED {
  color: var(--st-fail-text);
}
.dialog-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: var(--sp-3);
}
.grant-input {
  width: 16rem;
}
</style>
