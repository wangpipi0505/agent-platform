<script setup lang="ts">
import HostVersionPanel from "./HostVersionPanel.vue";
import { computed, onMounted, ref, watch } from "vue";
import PageHeader from "../../PageHeader.vue";
import PageError from "../../PageError.vue";
import DataPage from "../../../../shared/components/DataPage.vue";
import EmptyState from "../../../../shared/components/EmptyState.vue";
import StatusTag from "../../../../shared/components/StatusTag.vue";
import { usePageOperation, usePageTitle } from "../../usePageOperation";
import { integrationClient } from "../../../../shared/api";
import { dictValue } from "../../../../shared/dict";
import {
  ENVIRONMENTS,
  diagnoseStages,
  environmentLabel,
  parseApplications,
  parseBindings,
  parseConnections,
  parseCredential,
  parseProfiles,
  parseReleases,
  type ApplicationCredential,
  type ApplicationOption,
  type ConnectionProfile,
  type DiagnosticStage,
  type EnvironmentBinding,
  type IntegrationProfileView,
  type ReleaseView,
} from "./integration-console";

// F3-4 集成控制台嵌入模式（前端稿 §5.7）：embedded 时 appCode 取控制台页头的共享上下文
// （路由 query 持久），页头与智能体选择器由控制台承载；缺省 standalone 行为不变。
// U11：面板挂 DataPage 四段模型（智能体/环境选择进筛选区；只读诊断表为唯一滚动点外内容，
// 行数固定少，挂 .page-scroll 同构）；阶段状态改 StatusTag 双通道（diag.status 字典域）。
const props = defineProps<{ embedded?: boolean; appCode?: string }>();
if (!props.embedded) usePageTitle(() => "接入诊断");
const { api, busy, error, trace, operation } = usePageOperation();
const client = integrationClient(api);
const applications = ref<ApplicationOption[]>([]);
const localAppCode = ref("");
const appCode = computed({
  get: () => (props.embedded ? props.appCode || "" : localAppCode.value),
  set: (value) => { localAppCode.value = value; },
});
const environment = ref("production");
const releases = ref<ReleaseView[]>([]);
const profiles = ref<IntegrationProfileView[]>([]);
const connections = ref<ConnectionProfile[]>([]);
const bindings = ref<EnvironmentBinding[]>([]);
const credential = ref<ApplicationCredential | null>(null);
const credentialError = ref("");

const stages = computed<DiagnosticStage[]>(() =>
  diagnoseStages({
    environment: environment.value,
    releases: releases.value,
    profiles: profiles.value,
    connections: connections.value,
    bindings: bindings.value,
    credential: credential.value,
  }),
);

async function load() {
  if (busy.value || !appCode.value) return;
  await operation(async () => {
    if (!props.embedded && !applications.value.length) applications.value = parseApplications(await client.applications());
    releases.value = parseReleases(await client.configReleases(appCode.value));
    profiles.value = parseProfiles(await client.integrationProfiles(appCode.value));
    connections.value = parseConnections(await client.connectionProfiles());
    bindings.value = parseBindings(await client.environmentBindings());
    credentialError.value = "";
    try {
      credential.value = parseCredential(await client.applicationCredential(appCode.value), appCode.value);
    } catch (failure) {
      credential.value = null;
      credentialError.value = failure instanceof Error ? failure.message : "应用接入凭据不可读";
    }
  });
}

watch([appCode, environment], load);
onMounted(async () => {
  if (props.embedded) { await load(); return; }
  await operation(async () => {
    applications.value = parseApplications(await client.applications());
    if (!appCode.value && applications.value.length) appCode.value = applications.value[0].code;
  });
  await load();
});
</script>

<template>
  <!-- U11：DataPage 四段模型（D3 配置发布面板同构）；诊断表整表装载，total=null。 -->
  <DataPage :total="null">
    <template #header>
      <PageHeader v-if="!embedded" title="接入诊断" subtitle="按接入应用与环境组合只读投影，逐阶段显示安全状态；不发起业务运行，不显示凭据。" :busy="busy" @refresh="load" />
    </template>
    <template #error>
      <PageError :error="error" :trace="trace" />
    </template>
    <template #filters>
      <el-select v-if="!embedded" v-model="appCode" placeholder="选择智能体" :disabled="busy" aria-label="选择智能体" style="max-width: 20rem">
        <el-option v-for="application in applications" :key="application.code" :label="`${application.name}（${application.code}）`" :value="application.code" />
      </el-select>
      <el-select v-model="environment" :disabled="busy" aria-label="选择环境">
        <el-option v-for="item in ENVIRONMENTS" :key="item" :label="environmentLabel(item)" :value="item" />
      </el-select>
      <span class="muted">只读：本页不会创建会话、运行或审批。</span>
    </template>
    <div class="page-scroll">
      <p v-if="credentialError" class="muted">应用接入凭据：{{ credentialError }}（其余阶段仍按只读投影判断）</p>
      <HostVersionPanel v-if="appCode" :app-code="appCode" />
      <section class="panel" aria-label="分阶段状态">
        <h2>接入 ID：{{ appCode || "未选择" }} · {{ environmentLabel(environment) }}</h2>
        <EmptyState
          v-if="!appCode"
          variant="filtered"
          description="请先选择智能体；选择后按只读投影逐阶段诊断。"
          action-text=""
        />
        <template v-else>
          <el-table :data="stages" size="small">
            <el-table-column prop="label" label="阶段" width="120" />
            <el-table-column label="状态" width="140">
              <template #default="{ row }"><StatusTag domain="diag.status" :value="row.status" /></template>
            </el-table-column>
            <el-table-column prop="detail" label="说明" min-width="320" />
            <el-table-column prop="evidence" label="依据" width="180" />
          </el-table>
          <p class="muted">“UNKNOWN” 表示本控制台没有该阶段的只读投影，不能据此推断成功；敏感原值（token、SQL、堆栈）不会出现在本页。</p>
        </template>
      </section>
    </div>
  </DataPage>
</template>

<style scoped>
/* U11：DataPage 四段模型——诊断主体挂 .page-scroll（非表格内容既有模式）。 */
.page-scroll { height: 100%; overflow-y: auto; min-height: 0; }
.panel { border: 1px solid var(--el-border-color); border-radius: 8px; padding: 16px; min-width: 0; }
.muted { color: var(--el-text-color-secondary); }
</style>
