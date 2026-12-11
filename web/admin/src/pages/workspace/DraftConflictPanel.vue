<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { compareDrafts, mergeDrafts, type Choices, type DraftConflict, type DraftObject } from "./draft-conflict";
const props = defineProps<{ conflict: DraftConflict }>();
const emit = defineEmits<{apply:[draft:DraftObject,sensitive:boolean]; cancel:[]}>();
const choices = ref<Choices>({});
watch(() => props.conflict, () => { choices.value = {}; }, {flush:"sync"});
const rows = computed(() => compareDrafts(props.conflict.base, props.conflict.local, props.conflict.remote));
const sensitive = computed(() => rows.value.some(row => row.sensitive));
const ready = computed(() => rows.value.every(row => choices.value[row.path] || row.suggested));
function display(value: unknown) {
  if (value === undefined) return "（无此字段）";
  return typeof value === "string" ? value || "（空文本）" : JSON.stringify(value,null,2);
}
function apply() {
  if (ready.value) emit("apply",mergeDrafts(props.conflict.remote, rows.value, choices.value), sensitive.value);
}
</script>

<template>
  <section class="panel draft-conflict" aria-label="草稿冲突比较">
    <h2>草稿已被更新</h2>
    <p>已保留本地编辑。请核对服务器修订 {{ conflict.revision }} 的差异，选择要保留的值。</p>
    <p v-if="sensitive">权限、模型、工具或策略有变化，请逐项选择。保存后须重新预检当前候选。</p>
    <div v-for="row in rows" :key="row.path" class="field" :data-path="row.path">
      <strong>{{ row.path }}</strong>
      <dl><div v-for="([side,label]) in [['base','共同基线'],['local','本人值'],['remote','服务器值']] as const" :key="side">
        <dt>{{ label }}</dt><dd><pre>{{ display(row[side]) }}</pre></dd>
      </div></dl>
      <label>保留
        <select :aria-label="row.path + ' 保留值'" :value="choices[row.path] || row.suggested || ''" @change="choices[row.path] = ($event.target as HTMLSelectElement).value as 'local' | 'remote'">
          <option disabled value="">请选择</option><option value="local">本人值</option><option value="remote">服务器值</option>
        </select>
      </label>
    </div>
    <p v-if="!rows.length">此分区内容一致。可使用最新修订继续编辑。</p>
    <div class="actions"><el-button @click="emit('cancel')">返回本地编辑</el-button>
      <el-button type="primary" :disabled="!ready" @click="apply">应用选择到草稿</el-button></div>
  </section>
</template>

<style scoped>
.field { border-block-start:1px solid var(--line); padding-block:var(--sp-3); }
dl { display:grid; grid-template-columns:repeat(auto-fit,minmax(10rem,1fr)); gap:var(--sp-2); }
dd { margin:0; } pre { white-space:pre-wrap; overflow-wrap:anywhere; font:inherit; margin:var(--sp-1) 0; }
.field strong { overflow-wrap:anywhere; }
</style>
