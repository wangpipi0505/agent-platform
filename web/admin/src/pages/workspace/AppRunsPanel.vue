<script setup lang="ts">
import { onMounted, ref, watch } from "vue";
import { RouterLink } from "vue-router";
import PageError from "../../PageError.vue";
import { usePageOperation } from "../../usePageOperation";
import { displayTime, statusLabel } from "../resources/resource-format";

const props = defineProps<{ appCode: string }>();
const { api, busy, error, trace, operation } = usePageOperation();
const items = ref<any[]>([]);

async function load() {
  if (!props.appCode) return;
  const app = props.appCode;
  const code = encodeURIComponent(app);
  await operation(async () => {
    let records;
    try {
      records = (await api<any[]>(`/admin/runs?appCode=${code}`)).filter(
        run => run.appCode === app && !["DEBUG", "EVALUATION"].includes(run.triggerType),
      );
    } catch (problem) {
      if (!(problem instanceof Error) || !("status" in problem) || problem.status !== 403) throw problem;
      records = (await api<{ runs: any[] }>(`/v1/apps/${code}/sessions?mine=true&view=run-records`)).runs;
    }
    if (props.appCode === app) items.value = records;
  });
}
watch(() => props.appCode, () => void load());
onMounted(() => void load());
</script>

<template>
  <div class="panel">
    <PageError :error="error" :trace="trace" />
    <el-table v-loading="busy" :data="items">
      <el-table-column label="运行编码" min-width="260">
        <template #default="{ row }">
          <!-- F2-1：跳工作区语境的独立记录页（app-run-record），面包屑可锚回本面板；
               不再跳全局 /runs/:runId（其返回语境是运行监控）。 -->
          <RouterLink :to='{ name: "app-run-record", params: { code: props.appCode, runId: row.runId } }'>
            {{ row.runId }}
          </RouterLink>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="120">
        <template #default="{ row }">
          {{ row.statusLabel || statusLabel(row.status) }}
        </template>
      </el-table-column>
      <el-table-column label="开始时间" width="190">
        <template #default="{ row }">{{ displayTime(row.startedAt) }}</template>
      </el-table-column>
      <el-table-column label="结束时间" width="190">
        <template #default="{ row }">{{ displayTime(row.endedAt) }}</template>
      </el-table-column>
      <template #empty>暂无正式运行记录。</template>
    </el-table>
  </div>
</template>
