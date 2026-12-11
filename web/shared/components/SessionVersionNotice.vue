<script setup lang="ts">
import { ref, watch } from "vue";
import { useApi } from "../api";
import { watchSessionVersion } from "../session-versions";

const props = defineProps<{ fixed: any; visible: boolean; disabled?: boolean; diagnostics?: boolean }>();
const emit = defineEmits<{ create: [] }>();
const different = ref(false);
watch(() => [props.fixed, props.visible] as const, ([fixed, visible], _, cleanup) => {
  different.value = false;
  if (!visible || !fixed?.appCode || !fixed?.versionNo) return;
  const api = useApi();
  cleanup(watchSessionVersion(fixed, (path, signal) => api(path, "GET", undefined, signal), () => props.visible,
    value => { different.value = value; }, "sessions?mine=true&view=online-version"));
}, {immediate: true});
</script>
<template>
  <div v-if="fixed && (different || diagnostics)" class="session-version" role="status">
    <details v-if="diagnostics"><summary>会话版本</summary>
      <span>本会话 v{{ fixed.versionNo || '未知' }} · 体验 {{ fixed.experience?.experienceRev ?? '未知' }}</span>
    </details>
    <template v-if="different">本会话继续使用创建时的版本。
      <button type="button" :disabled="disabled" @click="emit('create')">新建会话使用当前版</button>
    </template>
  </div>
</template>
<style scoped>
.session-version { color: var(--muted, inherit); font-size: .875rem; }
.session-version button { cursor: pointer; color: inherit; text-decoration: underline; background: transparent; border: 0; }
</style>
