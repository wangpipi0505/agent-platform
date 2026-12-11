<script setup lang="ts">
import ErrorMessage from "../../shared/components/ErrorMessage.vue";
import SchemaForm from "../../shared/components/SchemaForm.vue";
import AssertionEditor from "../../shared/AssertionEditor.vue";
import { ref, watch, onBeforeUnmount } from 'vue';
import { useApi } from '../../shared/api';
import { describeAssertion, emptyAssertionDraft, buildAssertion, type AssertionDraft } from '../../shared/assertion';
const props = defineProps<{appCode:string}>();
const api = useApi();
const items = ref<any[]>([]), version = ref(''), dataset = ref<any>(), loading = ref(false), error = ref(''), manual = ref(false), manualVersion = ref('');
const hasMore = ref(false), afterVersion = ref('');
// U07：手工用例数组由裸 JSON textarea 改为用例行编辑表——inputs（结构化键值行）、
// expected+assertion（复用 shared/AssertionEditor）、safety（开关）逐列编辑；
// buildAssertion 生成与既有 API 一致的载荷（expected 按 ASSERTION 模式落位，缺省=EXACT）。
interface ManualCaseRow { inputs: Record<string, unknown>; safety: boolean; assertion: AssertionDraft; }
const manualRows = ref<ManualCaseRow[]>([]);
function addRow() { manualRows.value.push({ inputs: {}, safety: false, assertion: emptyAssertionDraft() }); }
function removeRow(index: number) { manualRows.value.splice(index, 1); }
let active = true, generation = 0, sequence = 0, controller = new AbortController();
function failure(e:any) { if(e.name!=='AbortError') error.value = e.status===403 ? '当前账号没有读取评测数据集的权限。' : e.message; }
async function load(more=false) {
  const current=generation, ticket=++sequence; loading.value=true; error.value='';
  try {const query=new URLSearchParams({appCode:props.appCode,limit:'20'}); if(more && afterVersion.value)query.set('afterVersion',afterVersion.value);
    const data=await api('/admin/evaluation-datasets?'+query,'GET',undefined,controller.signal);
    if(!active||current!==generation||ticket!==sequence)return;
    items.value=more?[...items.value,...data.items]:data.items;hasMore.value=data.hasMore;afterVersion.value=data.nextAfterVersion;
  } catch(e) {if(active&&current===generation&&ticket===sequence)failure(e);} finally{if(active&&current===generation&&ticket===sequence)loading.value=false;}
}
async function select() {
  dataset.value=undefined;const current=generation,ticket=++sequence,selected=version.value;error.value='';
  if(!selected)return;loading.value=true;
  try{const data=await api(`/admin/evaluation-datasets/${encodeURIComponent(props.appCode)}/${encodeURIComponent(selected)}`,'GET',undefined,controller.signal);
    if(active&&current===generation&&ticket===sequence&&selected===version.value&&!manual.value)dataset.value=data;
  }catch(e){if(active&&current===generation&&ticket===sequence)failure(e);}finally{if(active&&current===generation&&ticket===sequence)loading.value=false;}
}
function collect() {
  if(manual.value) {
    if(!manualVersion.value.trim()||!manualRows.value.length)throw Error('请填写数据集版本与至少一条用例');
    const cases=manualRows.value.map(row=>{
      // 与既有 API 载荷逐字段一致：未写断言（EXACT）的用例省略 assertion 字段（缺失等价 EXACT）。
      const config=buildAssertion(row.assertion,row.safety);
      const item:Record<string,unknown>={inputs:JSON.parse(JSON.stringify(row.inputs||{})),expected:config.expected,safety:row.safety};
      if(config.assertion!=='EXACT')item.assertion=config.assertion;
      return item;
    });
    return {datasetVersion:manualVersion.value.trim(),cases};
  }
  if(loading.value||!dataset.value||dataset.value.datasetVersion!==version.value)throw Error('请选择并载入已保存的数据集版本');
  return {datasetVersion:dataset.value.datasetVersion,cases:JSON.parse(JSON.stringify(dataset.value.cases))};
}
watch(()=>props.appCode,()=>{generation++;sequence++;controller.abort();controller=new AbortController();items.value=[];version.value='';dataset.value=undefined;manual.value=false;manualVersion.value='';manualRows.value=[];void load();},{immediate:true});
watch(manual,()=>{sequence++;loading.value=false;dataset.value=undefined;if(!manual.value&&version.value)void select();});
onBeforeUnmount(()=>{active=false;generation++;controller.abort();});defineExpose({collect});
</script>
<template>
  <el-form v-if="!manual" label-position="top"><el-form-item label="已保存的数据集版本"><el-select v-model="version" aria-label="已保存的数据集版本" placeholder="选择由测试输入提升的版本" :disabled="loading" @change="select"><el-option v-for="item in items" :key="item.datasetVersion" :value="item.datasetVersion" :label="item.datasetVersion" /></el-select></el-form-item></el-form>
  <div v-if="!manual" class="actions"><el-button :disabled="loading" @click="load()">刷新数据集</el-button><el-button v-if="hasMore" :disabled="loading" @click="load(true)">载入更多版本</el-button></div>
  <p v-if="loading" class="muted" role="status">正在载入数据集…</p><p v-else-if="!manual && !items.length && !error" class="muted">暂无已保存数据集。可在调试页将命名输入提升为评测用例。</p>
  <p v-if="dataset && !manual" class="muted" role="status">已载入 {{dataset.cases.length}} 条不可变用例，执行时使用此版本保存的输入、预期值与断言。</p>
  <ul v-if="dataset && !manual" class="muted" aria-label="已保存用例与断言"><li v-for="(item,index) in dataset.cases" :key="item.id ?? index">{{item.id ?? '（无标识）'}} · {{item.safety ? '安全用例' : '普通用例'}} · {{describeAssertion(item.assertion)}}</li></ul>
  <ErrorMessage :error="error" />
  <details @toggle="manual=($event.target as HTMLDetailsElement).open"><summary>高级：手工填写用例</summary><p class="muted">未写断言（EXACT）的用例按整份输出逐字段相等判分；请独立填写预期值。相同版本不能覆盖已有内容。</p>
    <el-form label-position="top"><el-form-item label="手工数据集版本"><el-input v-model="manualVersion" aria-label="手工数据集版本"/></el-form-item></el-form>
    <div v-if="!manualRows.length" class="muted" role="status">暂无用例行；点击「添加用例」开始。</div>
    <div class="case-grid" role="table" aria-label="手工用例行编辑表">
      <div class="case-head" role="row"><span role="columnheader">用例</span><span role="columnheader">输入 inputs</span><span role="columnheader">安全用例</span><span role="columnheader">预期与断言 expected / assertion</span></div>
      <div v-for="(row,index) in manualRows" :key="index" class="case-row" role="row" :data-case-row="index">
        <div class="case-cell case-index" role="cell">第 {{ index + 1 }} 条<el-button text type="danger" @click="removeRow(index)">移除</el-button></div>
        <div class="case-cell" role="cell"><SchemaForm v-model="row.inputs" :schema="{ type: 'object' }" label="inputs" /></div>
        <div class="case-cell case-safety" role="cell"><el-switch v-model="row.safety" aria-label="安全用例" /></div>
        <div class="case-cell" role="cell"><AssertionEditor v-model:draft="row.assertion" :safety="row.safety" /></div>
      </div>
    </div>
    <el-button type="primary" plain @click="addRow">添加用例</el-button>
  </details>
</template>
<style scoped>
.case-grid{width:100%;margin:.5rem 0 .75rem;display:flex;flex-direction:column;gap:.5rem}
.case-head{display:grid;grid-template-columns:7rem minmax(16rem,1fr) 6rem minmax(20rem,1.4fr);gap:.75rem;color:var(--muted,#909399);font-size:var(--text-meta,12px)}
.case-row{display:grid;grid-template-columns:7rem minmax(16rem,1fr) 6rem minmax(20rem,1.4fr);gap:.75rem;border:1px solid var(--line,#dcdfe6);border-radius:var(--radius,6px);padding:.5rem}
.case-index{display:flex;flex-direction:column;gap:.25rem;color:var(--muted,#909399)}
.case-safety{padding-top:2rem}
@container (max-width: 780px) { .case-head {display:none} .case-row {grid-template-columns:minmax(0,1fr)} .case-safety {padding-top:0} }
.case-grid{container-type:inline-size}
</style>
