<script setup lang="ts">
import { ref, watch } from "vue";
import { useApi, useAuth } from "../../../../shared/api";
import { environmentLabel } from "./integration-console";

const props = defineProps<{ appCode: string }>();
type Report = { host: string; environment?: string; appVersion?: number; configReleaseId?: string;
  experienceRev?: number; sdkVersion?: string; reportedAt?: string };
const rows = ref<Report[]>([]);
const error = ref(false), busy = ref(false), refresh = ref(0);
const auth = useAuth();
watch(() => [props.appCode, auth.generation, refresh.value] as const, async ([code], _, cleanup) => {
  const request = new AbortController();
  cleanup(() => request.abort());
  rows.value = []; error.value = false; busy.value = !!code;
  if (!code) return;
  try {
    const result = await useApi()<Report[]>("/admin/apps/" + encodeURIComponent(code) + "/host-reports",
      "GET", undefined, request.signal);
    if (!Array.isArray(result)) throw Error();
    if (!request.signal.aborted) rows.value = result;
  } catch { if (!request.signal.aborted) error.value = true; }
  finally { if (!request.signal.aborted) busy.value = false; }
}, {immediate:true});
</script>
<template>
  <section class="host-versions" aria-label="宿主生效">
    <h3>宿主生效</h3>
    <p v-if="busy" role="status">正在核对宿主回报…</p>
    <p v-else-if="error" role="status">宿主状态未知，暂时无法读取回报。</p>
    <p v-else-if="!rows.length">宿主状态未知，尚无接入档案或回报。</p>
    <ul v-else><li v-for="row in rows" :key="row.host + '/' + row.environment">
      <strong>{{ row.host }}</strong> · {{ row.environment ? environmentLabel(row.environment) : "环境未知" }} ·
      <template v-if="row.reportedAt">
        最后回报 {{ new Date(row.reportedAt).toLocaleString() }} · SDK {{ row.sdkVersion }} · 应用 v{{ row.appVersion }} ·
        {{ row.configReleaseId ? '配置 ' + row.configReleaseId + ' / 体验 ' + row.experienceRev : '平台默认配置' }}
      </template>
      <template v-else>未知（未回报）</template>
    </li></ul>
    <el-button text :disabled="busy" @click="refresh++">刷新回报</el-button>
  </section>
</template>
