<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useApi } from "../../../../shared/api";
import { compareDrafts, mergeDrafts, type DraftObject, type Choices } from "./draft-conflict";
const props = defineProps<{
  code:string; draft:DraftObject; baseline:DraftObject; online:number|null;
  fromVersion:(snapshot:DraftObject) => DraftObject; editable:boolean;
}>();
const emit = defineEmits<{close:[];restore:[draft:DraftObject,sensitive:boolean]}>();
const api = useApi();
const versions = ref<any[]>([]), origin = ref("saved"), selected = ref<string[]>([]);
const snapshot = ref<DraftObject | null>(null), error = ref(""), listError=ref("");
const path = "/admin/apps/" + encodeURIComponent(props.code) + "/versions";
api<any[]>(path).then(list=>{versions.value=list;}).catch(e=>{listError.value=e.message || "读取版本列表失败";});
watch(origin, async (version,_,onCleanup) => {
  let relevant = true;
  onCleanup(()=>{relevant = false;});
  snapshot.value = null;
  selected.value = [];
  error.value = "";
  if (version === "saved") { snapshot.value = props.baseline; return; }
  try {
    const detail = await api<DraftObject>(path + "/" + encodeURIComponent(version));
    if (relevant) snapshot.value = props.fromVersion(detail);
  } catch (e:any) { if (relevant) error.value = e.message || "读取版本失败"; }
},{immediate:true});
const rows = computed(() => snapshot.value ? compareDrafts(props.draft,snapshot.value,props.draft) : []);
function restore() {
  if (!props.editable || !selected.value.length) return;
  const choices:Choices = {};
  for (const row of rows.value) choices[row.path] = selected.value.includes(row.path) ? "local" : "remote";
  emit("restore",mergeDrafts(props.draft,rows.value,choices),rows.value.some(r=>r.sensitive && choices[r.path] === "local"));
}
const show = (v: unknown) => v === undefined ? "（无此字段）" : typeof v === "string" ? v : JSON.stringify(v,null,2);
</script>
<template>
  <el-drawer :model-value="true" title="比较与恢复" size="min(40rem, 95vw)" @close="emit('close')">
    <label>比较来源
      <select v-model="origin" aria-label="比较来源"><option value="saved">上次保存的草稿</option>
        <option v-for="version in versions" :key="version.versionNo" :value="String(version.versionNo)">v{{ version.versionNo }}{{ version.versionNo === online ? '（当前在线）' : '' }}</option>
      </select>
    </label>
    <p v-if="listError || error" role="alert">{{ error || listError }}</p>
    <p v-if="snapshot && !rows.length">当前分区与所选版本内容一致。</p>
    <p v-if="rows.length">选择要恢复的字段，应用后可继续编辑并保存草稿。</p>
    <div v-for="row in rows" :key="row.path" class="difference">
      <label><input v-if="editable" v-model="selected" :value="row.path" type="checkbox"/> {{row.path}}</label>
      <dl><dt>所选版本</dt><dd>{{ show(row.local) }}</dd><dt>当前编辑</dt><dd>{{ show(row.remote) }}</dd></dl>
    </div>
    <template #footer><el-button @click="emit('close')">关闭</el-button><el-button v-if="editable" type="primary" :disabled="!selected.length" @click="restore">恢复所选字段到草稿</el-button></template>
  </el-drawer>
</template>
<style scoped>
.difference {padding-block:var(--sp-2);border-bottom:1px solid var(--line);overflow-wrap:anywhere;}
dt {color:var(--muted);} dd {margin:var(--sp-1) 0;white-space:pre-wrap;}
</style>