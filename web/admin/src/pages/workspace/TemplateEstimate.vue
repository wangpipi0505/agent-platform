<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useApi, useAuth } from "../../../../shared/api";
import type { PromptVariable } from "../resources/prompt-template-form";

const props = defineProps<{code: string; version:number; row?: {variables?: PromptVariable[]; sha256?: string} }>();
const api = useApi();
const auth = useAuth();
const fields = computed(() => (props.row?.variables ?? []).filter(field => typeof field?.name === "string"));
const inputs = ref<Record<string,string>>({});
const issue = ref("");
const estimate = ref<number>();
const busy = ref(false);
let generation = 0;
function resetResult() {
  generation++;
  estimate.value = undefined;
  issue.value = "";
  busy.value = false;
}
watch(() => props.row, () => {
  inputs.value = {};
  for (const field of fields.value) {
    if (field.defaultValue != null) inputs.value[field.name] = typeof field.defaultValue === "string" ? field.defaultValue : JSON.stringify(field.defaultValue);
  }
  resetResult();
}, {immediate:true});
watch(inputs, resetResult, {deep:true, flush:"sync"});
const missing = computed(() => fields.value.filter(field => field.required && !inputs.value[field.name]?.trim()).map(field => field.name));

async function calculate() {
  if (busy.value || missing.value.length || !props.row) return;
  const ticket = ++generation;
  busy.value = true;
  issue.value = "";
  estimate.value = undefined;
  try {
    const variables: Record<string, unknown> = {};
    for (const field of fields.value) {
      const raw = inputs.value[field.name];
      if (!raw?.trim()) continue;
      if (!field.type || field.type === "string") variables[field.name] = raw;
      else {
        try { variables[field.name] = JSON.parse(raw); }
        catch { throw Error(`请按 ${field.type} 类型填写 ${field.name}`); }
      }
    }
    const result = await api<{tokenCountEstimate?:number}>(`/admin/prompt-templates/${encodeURIComponent(props.code)}/versions/${props.version}/render`, "POST", {variables});
    if (ticket !== generation) return;
    if (typeof result.tokenCountEstimate !== "number" || !Number.isSafeInteger(result.tokenCountEstimate) || result.tokenCountEstimate < 0) throw Error("模板服务未返回有效估算。");
    estimate.value = result.tokenCountEstimate;
  } catch (error) {
    if (ticket === generation) issue.value = error instanceof Error ? error.message : "模板估算暂时不可用。";
  } finally {
    if (ticket === generation) busy.value = false;
  }
}
</script>
<template>
  <details aria-label="模板输入开销">
    <summary>估算模板输入开销</summary>
    <p class="muted">模板服务按 v{{ version }} 插值后的正文每四个 Unicode 码点估算一个 token，向上取整。会话、工具、输出和供应商计费另计。</p>
    <template v-if="row">
      <el-form-item v-for="field in fields" :key="field.name" :label="field.name">
        <el-input v-model="inputs[field.name]" :aria-label="'估算变量 ' + field.name" :placeholder="field.desc || field.type" />
      </el-form-item>
      <p v-if="missing.length" class="muted">待填写必需变量 {{ missing.join('、') }}</p>
      <el-button :disabled="busy || !!missing.length || !auth.can('edit')" :loading="busy" @click="calculate">按本次输入估算</el-button>
      <output v-if="estimate != null" aria-live="polite"> 模板输入约 {{ estimate }} tokens</output>
      <p v-if="issue" role="alert">{{ issue }}</p>
    </template>
    <p v-else class="muted">当前无法核实所选版本的正文及变量。</p>
  </details>
</template>
