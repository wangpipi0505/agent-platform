<script setup lang="ts">
import HostVersionPanel from "../integration/HostVersionPanel.vue";
import ErrorMessage from "../../../../shared/components/ErrorMessage.vue";
import BusinessCategorySelect from "../../BusinessCategorySelect.vue";
import VersionBundleExportDialog from "./VersionBundleExportDialog.vue";
import { computed, onMounted, ref, watch } from "vue";
import ApplicationHistory from "../../ApplicationHistory.vue";
import { integrationClient, useApi, useAuth } from "../../../../shared/api";
import { isBundleVersion, type BundleSource } from "../../../../shared/api-bundles";
import { displayTime, statusLabel } from "../resources/resource-format";

import { confirmDanger } from "../../../../shared/components/DangerConfirm";
const props = defineProps<{
  app: any;
  code: string;
  versions: any[];
  busy: boolean;
  refreshKey: number;
  guardEdits?: () => Promise<boolean>;
}>();

const api = useApi();
const auth = useAuth();
const skills = ref<any[]>([]);
const models = ref<any[]>([]);
const templates = ref<any[]>([]);
onMounted(async () => {
  const capabilities = auth.user?.capabilities as string[] | undefined;
  const results = await Promise.allSettled([
    !capabilities || capabilities.includes("skill.manage") ? api<any[]>("/admin/skills") : [],
    !capabilities || capabilities.includes("model.manage") ? api<any[]>("/admin/model-entries") : [],
    !capabilities || auth.can("edit") ? api<any[]>("/admin/prompt-templates") : [],
  ]);
  if (results[0].status === "fulfilled") skills.value = results[0].value || [];
  if (results[1].status === "fulfilled") models.value = results[1].value || [];
  if (results[2].status === "fulfilled") templates.value = results[2].value || [];
});

// 概览直接回答「这个智能体用了什么」：模型、提示词、技能/工具各自解析成可读名称。
const bindingRows = computed(() => {
  const config = props.app?.config ?? {};
  const rows: any[] = [];
  const modelEntryId = config.modelBinding?.modelEntryId;
  if (modelEntryId) {
    const model = models.value.find((item) => item.id === modelEntryId);
    rows.push({
      kind: "推理模型",
      name: model?.displayName ?? model?.name ?? modelEntryId,
      code: model?.modelId ?? modelEntryId,
      version: model?.version ? `v${model.version}` : "—",
    });
  }
  for (const ref of config.promptRefs ?? []) {
    const template = templates.value.find((item) => item.code === ref.code);
    rows.push({
      kind: "提示词模板",
      name: template?.name ?? ref.code,
      code: ref.code,
      version: `v${ref.version ?? template?.currentVersion ?? 1}`,
    });
  }
  for (const ref of config.skillRefs ?? []) {
    const skill = skills.value.find((item) => item.code === ref.code);
    rows.push({
      kind: "技能 / 工具",
      name: skill?.name ?? ref.code,
      code: ref.code,
      version: `v${ref.version ?? skill?.currentVersion ?? 1}`,
    });
  }
  return rows;
});
const knowledgeBases = computed(() => props.app?.config?.knowledgeBases ?? []);
const flowNodeCount = computed(() => props.app?.definition?.nodes?.length ?? 0);
const emit = defineEmits<{
  (e: "lifecycle", action: string): void;
  (e: "save-metadata"): void;
  (e: "reload"): void;
}>();
const brand = ref("读取中");
watch(() => [props.code, auth.generation], async (_, __, onCleanup) => {
  let current = true;
  onCleanup(() => { current = false; });
  brand.value = "读取中";
  try {
    const experience: any = await integrationClient(useApi()).experience(props.code);
    if (current) brand.value = experience?.revisions?.at(-1)?.resultPresentation?.assistantBrand?.style === "custom" ? "已自定义" : "平台默认";
  } catch (e: any) {
    if (current) brand.value = e.status === 404 && e.code === "CONFIG_REF_NOT_FOUND" ? "平台默认" : "未读取";
  }
}, { immediate: true });
const onlineSnapshot = ref<Record<string, any> | null>(null), snapshotError = ref("");
let snapshotRequest = 0;
watch(() => [props.code, props.app.currentVersionNo, auth.generation], () => {
  snapshotRequest++; onlineSnapshot.value = null; snapshotError.value = "";
});
async function compareDraft(event: Event) {
  if (!(event.target as HTMLDetailsElement).open || onlineSnapshot.value || !props.app.currentVersionNo) return;
  const id = ++snapshotRequest;
  try {
    const value = await useApi()<Record<string, any>>(`/admin/apps/${encodeURIComponent(props.code)}/versions/${props.app.currentVersionNo}`);
    if (id === snapshotRequest) onlineSnapshot.value = value;
  } catch (problem) { if (id === snapshotRequest) snapshotError.value = problem instanceof Error ? problem.message : "读取在线快照失败"; }
}
const changes = computed(() => {
  const online = onlineSnapshot.value;
  if (!online) return [];
  const fields = [["管理名称","name"],["说明","description"],["领域","domain"],["业务分类","bizCategory"],["标签","tags"],["编排","definition"]];
  const configFields = new Set([...Object.keys(online.config || {}),...Object.keys(props.app.config || {})]);
  const changed = fields.filter(([,key]) => JSON.stringify(online[key]) !== JSON.stringify(props.app[key])).map(([name]) => name);
  const labels: Record<string,string> = {systemPrompt:"系统提示词", modelBinding:"推理模型",skillRefs:"工具绑定",guard:"权限",requiredLabels:"出站分类",inputs:"输入",output:"输出",promptRefs:"提示词模板"};
  for (const key of configFields) if (JSON.stringify(online.config?.[key]) !== JSON.stringify(props.app.config?.[key])) changed.push(labels[key] || key);
  return changed;
});
const mockMode = import.meta.env.VITE_MOCK === "true";
const bundleSource = ref<BundleSource>();
const canExportBundle = computed(() => !mockMode && Boolean(auth.token) &&
  auth.user?.capabilities?.includes("agent.publish") === true);
watch(() => [props.code, auth.generation, canExportBundle.value], () => { bundleSource.value = undefined; }, { flush: "sync" });
function selectBundleVersion(row: unknown) {
  if (canExportBundle.value && isBundleVersion(row)) {
    bundleSource.value = { appCode: props.code, versionNo: row.versionNo, candidateSha256: row.candidateSha256 };
  }
}
type VersionCount = {versionNo: number; activeSessions: number | null; pendingWrites: number | null};
type VersionImpact = {appCode: string; observedAt: string; versions: VersionCount[]};
const impact = ref<VersionImpact | null>(null);
let impactRequest = 0;
async function readImpact() {
  const id = ++impactRequest;
  const code = props.code;
  impact.value = null;
  if (mockMode || !auth.can("edit") || !code) return;
  try {
    const result = await api<VersionImpact>(`/admin/apps/${encodeURIComponent(code)}/version-impact`);
    if (id === impactRequest && result?.appCode === code && Number.isFinite(Date.parse(result.observedAt))
        && Array.isArray(result.versions)) impact.value = result;
  } catch { /* Without a verified aggregate the two counters stay unknown. */ }
}
watch(() => [props.code, props.refreshKey, props.app.currentVersionNo, auth.generation, auth.can("edit")], readImpact, {immediate:true});
function impactCounts(versionNo: number) {
  const rows = impact.value?.versions.filter(row => row?.versionNo === versionNo);
  const row = rows?.length === 1 ? rows[0] : null;
  const count = (value: number | null | undefined) =>
    typeof value === "number" && Number.isSafeInteger(value) && value >= 0 ? String(value) : "未知";
  return {sessions: count(row?.activeSessions), writes: count(row?.pendingWrites)};
}
function impactSummary(versionNo: number) {
  const counts = impactCounts(versionNo);
  return `v${versionNo} 进行中会话 ${counts.sessions}，待写操作 ${counts.writes}`;
}
const versionBusy = ref(false), versionError = ref("");
async function versionAction(versionNo: number, action: "restore" | "activate") {
  if (versionBusy.value || (props.guardEdits && !await props.guardEdits())) return;
  versionBusy.value = true;
  versionError.value = "";
  const appCode = props.code, expectedVersion = props.app.currentVersionNo, generation = auth.generation;
  const current = () => props.code === appCode && props.app.currentVersionNo === expectedVersion && auth.generation === generation;
  const path = `/admin/apps/${encodeURIComponent(appCode)}`;
  try {
    if (action === "activate" && !mockMode) {
      const list = await api<any[]>(`/admin/config-releases?appCode=${encodeURIComponent(props.code)}`);
      const target = props.versions.find(row => row.versionNo === versionNo);
      const invalid = list.filter(row => row.status === "ACTIVE" && (row.appVersion !== versionNo || row.candidateSha256 !== target?.candidateSha256));
      if (invalid.length) throw new Error("请在维护窗口停用不匹配的环境配置：" + invalid.map(row => row.activationScope).join("、"));
    }
    const restore = action === "restore";
    let reason;
    if (restore) {
      if (!await confirmDanger({title:"恢复历史草稿", message:`使用 v${versionNo} 的已发布内容替换当前草稿？`, confirmText:"恢复草稿"})) return;
    } else {
      const {ElMessageBox} = await import("element-plus");
      await readImpact();
      if (!current()) return;
      const choice = await ElMessageBox.prompt(
        `将 ${props.app.name} 的新会话从 v${props.app.currentVersionNo} 切换至 v${versionNo}。已有会话保留原版本。${impactSummary(expectedVersion)}。${impactSummary(versionNo)}。`,
        "切换在线版本", {type:"warning", confirmButtonText:"确认切换", cancelButtonText:"取消",
          inputPlaceholder:"填写切换原因", inputValidator: value => !!value?.trim() && value.trim().length <= 256 || "请填写 1 至 256 字的原因"}
      ).catch(() => null);
      if (!choice) return;
      reason = choice.value.trim();
    }
    if (!current()) return;
    if (!restore && !mockMode) {
      await api(path + "/rollback", "POST", {versionNo, expectedCurrentVersionNo: expectedVersion, reason});
      const online = await api<any>(path);
      if (online.currentVersionNo !== versionNo) throw new Error("未核实版本切换，请刷新重读。");
    } else {
      await api(`${path}/versions/${versionNo}/${action}`, "POST", { draftRev: props.app.draftRev });
    }
    emit("reload");
  } catch (e) { versionError.value = e instanceof Error ? e.message : "版本操作失败"; }
  finally { versionBusy.value = false; }
}
</script>

<template>
  <div>
    <div class="row">
      <span class="muted">应用信息与生命周期</span>
      <div class="actions">
        <el-button
          v-if="app.currentVersionNo && !['DISABLED', 'ARCHIVED'].includes(app.status)"
          v-permission="'edit'"
          @click="emit('lifecycle', 'disable')"
          >停用应用</el-button
        >
        <el-button
          v-if="app.status === 'DISABLED'"
          v-permission="'edit'"
          @click="emit('lifecycle', 'enable')"
          >启用应用</el-button
        >
        <el-button
          v-if="app.status === 'DISABLED'"
          type="danger"
          plain
          v-permission="'edit'"
          @click="emit('lifecycle', 'archive')"
          >归档应用</el-button
        >
      </div>
    </div>
    <div class="grid">
      <div class="panel">
        <div class="muted">生命周期</div>
        <h2>
          <span :class="['status', app.status]">{{
            app.statusLabel || statusLabel(app.status)
          }}</span>
          <small v-if="app.currentVersionNo && app.status === 'DRAFT'"
            >已发布 v{{ app.currentVersionNo }}，新草稿待发布</small
          >
        </h2>
      </div>
      <div class="panel">
        <div class="muted">草稿修订</div>
        <h2>{{ app.draftRev }}</h2>
      </div>
      <div class="panel">
        <div class="muted">当前发布版本</div>
        <h2>{{ app.currentVersionNo || "尚未发布" }}</h2>
      </div>
    </div>
    <div class="panel">
      <details v-if="app.currentVersionNo" @toggle="compareDraft">
        <summary>对比在线与草稿</summary>
        <ErrorMessage v-if="snapshotError" :error="snapshotError"/>
        <template v-else-if="onlineSnapshot"><p>在线 v{{ onlineSnapshot.versionNo }} · {{onlineSnapshot.publicationTarget === 'NON_PRODUCTION' ? '非生产' : onlineSnapshot.publicationTarget === 'PRODUCTION' ? '生产' : '目标环境未记录'}}　当前草稿修订 {{ app.draftRev }}</p>
          <p>{{ changes.length ? '已修改：' + changes.join('、') : '草稿内容与在线快照一致' }}</p>
        </template><p v-else>正在读取在线快照…</p>
      </details>
      <p class="assistant-style">助手样式　{{ brand }}　<router-link :to="{path:'/integration/console',query:{app:code,panel:'theme'}}">自定义品牌</router-link></p>
      <h2>这个智能体使用的模型、提示词与工具</h2>
      <el-table :data="bindingRows">
        <el-table-column prop="kind" label="类型" width="140" />
        <el-table-column prop="name" label="名称" />
        <el-table-column prop="code" label="编码" width="220" />
        <el-table-column prop="version" label="版本" width="90" />
        <template #empty>尚未绑定模型、提示词或技能，请到「编排」页配置。</template>
      </el-table>
      <p class="muted">
        知识库：{{ knowledgeBases.length ? knowledgeBases.join("、") : "未绑定" }}
        <template v-if="app.type === 'FLOW'">
          · 流程节点 {{ flowNodeCount }} 个（见「编排」页）
        </template>
      </p>
    </div>
    <div class="panel">
      <el-collapse v-if="auth.can('edit')">
        <el-collapse-item title="编辑智能体名称与分类">
          <el-form label-position="left" label-width="6rem">
            <el-form-item label="管理名称"><el-input v-model="app.name" /></el-form-item>
            <el-form-item label="说明">
              <el-input v-model="app.description" type="textarea" />
            </el-form-item>
            <el-form-item label="专业领域">
              <el-input v-model="app.domain" />
            </el-form-item>
            <el-form-item label="业务分类">
              <BusinessCategorySelect v-model="app.bizCategory" />
            </el-form-item>
            <el-form-item label="标签">
              <el-select v-model="app.tags" multiple filterable allow-create>
                <el-option v-for="tag in app.tags || []" :key="tag" :value="tag" />
              </el-select>
            </el-form-item>
          </el-form>
          <el-button
            type="primary"
            :loading="busy"
            v-permission="'edit'"
            @click="emit('save-metadata')"
            >保存应用信息</el-button
          >
        </el-collapse-item>
      </el-collapse>
      <HostVersionPanel v-if="!mockMode" :app-code="code" />
      <h2>版本记录</h2><ErrorMessage :error="versionError" />
      <p class="muted">进行中会话按正在处理的轮次去重，待写操作统计已登记且尚未结束的写调用。<template v-if="impact">统计时间 {{ displayTime(impact.observedAt) }}。</template></p>
      <el-table :data="versions">
        <el-table-column prop="versionNo" label="版本" />
        <el-table-column label="发布人"><template #default="{ row }">{{ row.publishedBy || '未知' }}</template></el-table-column>
        <el-table-column label="关联评测"><template #default="{ row }">{{ row.evalReportId || '未知' }}</template></el-table-column>
        <el-table-column label="当前引用环境"><template #default="{ row }">{{ Array.isArray(row.activeScopes) ? row.activeScopes.join('、') || '无' : '未知' }}</template></el-table-column>
        <el-table-column label="进行中会话 / 待写操作"><template #default="{ row }">{{ impactCounts(row.versionNo).sessions }} / {{ impactCounts(row.versionNo).writes }}</template></el-table-column>
        <el-table-column prop="candidateSha256" label="候选摘要" />
        <el-table-column label="发布时间">
          <template #default="{ row }">{{ displayTime(row.publishedAt ?? row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="版本操作" :min-width="canExportBundle ? 330 : 240">
          <template #default="{ row }">
            <el-button v-permission="'edit'" text :disabled="busy || versionBusy"
              @click="versionAction(row.versionNo, 'restore')">恢复为草稿</el-button>
            <el-button v-permission="'edit'" text :disabled="busy || versionBusy || row.versionNo === app.currentVersionNo"
              @click="versionAction(row.versionNo, 'activate')">{{ row.versionNo === app.currentVersionNo ? '当前在线版本' : '切换至此版' }}</el-button>
            <el-button v-if="canExportBundle" text :disabled="!isBundleVersion(row)"
              @click="selectBundleVersion(row)">导出离线包</el-button>
          </template>
        </el-table-column>
        <template #empty>尚无发布版本，请先完成配置、调试与评测。</template>
      </el-table>
    </div>
    <ApplicationHistory
      :app-code="code"
      :versions="versions"
      :revision="refreshKey"
    />
    <VersionBundleExportDialog v-if="bundleSource && canExportBundle" :source="bundleSource"
      @close="bundleSource = undefined" />
  </div>
</template>
