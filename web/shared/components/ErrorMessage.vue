<script setup lang="ts">
import { getCurrentInstance, watch } from "vue";
import { ElMessage } from "element-plus";

const props = defineProps<{ error?: string; trace?: string }>();
const context = getCurrentInstance()?.appContext;

watch(() => [props.error, props.trace] as const, ([error, trace]) => {
  if (!error || typeof document === "undefined") return;
  ElMessage({
    type: "error",
    message: trace ? `${error}（追踪编号 ${trace}）` : error,
    appendTo: document.body,
    grouping: true,
    showClose: true,
    duration: 6000,
  }, context);
}, { immediate: true });
</script>

<template></template>
