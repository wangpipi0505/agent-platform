<script setup lang="ts">
import {computed, onScopeDispose, ref, watch} from 'vue';
import {useApi, useAuth} from '../api';
import type {ConfirmationCounts} from '../api-confirmation';

defineProps<{explain?:boolean}>();
const auth=useAuth(), api=useApi();
const allowed=computed(()=>!!auth.token && auth.roles.some(role=>['ADMIN','APPROVER','BUILDER','EDITOR'].includes(role)));
const categories=[['publishReview','发布评审'],['highRisk','高危确认'],['planConfirmation','计划确认'],['draftMemory','草稿记忆']] as const;
const counts=ref<ConfirmationCounts>(), readAt=ref(''), error=ref(''), loading=ref(false);
let pending:AbortController|undefined;
function clear() {
  pending?.abort(); pending=undefined; counts.value=undefined; readAt.value=''; error.value=''; loading.value=false;
}
watch(()=>[auth.generation,auth.user?.principalId,auth.roles.join(',')],clear,{flush:'sync'});
onScopeDispose(clear);
async function read() {
  if (!allowed.value || loading.value) return;
  clear();
  const request=new AbortController();
  pending=request; loading.value=true;
  try {
    const value=await api<ConfirmationCounts>('/admin/confirmation-center/counts','GET',undefined,request.signal);
    if (pending!==request) return;
    if (!value || ![...categories.map(([key])=>value[key]),value.total].every(n=>Number.isSafeInteger(n) && n>=0)
        || categories.reduce((n,[key])=>n+value[key],0)!==value.total) throw Error('invalid counts');
    counts.value=value; readAt.value=new Date().toLocaleString();
  } catch (cause:any) {
    if (pending===request) error.value=cause?.status===403 ? '当前账号没有查看个人待办的权限。' : '未能读取个人待办，请重试。';
  } finally {
    if (pending===request) loading.value=false;
  }
}
</script>
<template>
  <small v-if="explain">工具结果按接入账号可见范围统计。</small>
  <section v-if="allowed" class="personal-confirmations" aria-label="我的待办">
    <button type="button" :disabled="loading" @click="read">{{loading?'正在读取…':counts?'刷新我的待办':'查看我的待办'}}</button>
    <div v-if="counts" role="status">
      <p><strong>当前登录账号可见的待办合计 {{counts.total}} 项</strong></p>
      <dl><template v-for="[key,label] in categories" :key="key"><dt>{{label}}</dt><dd>{{counts[key]}}</dd></template></dl>
      <small>来源为平台确认中心 · 本次读取于 {{readAt}}</small>
    </div>
    <p v-if="error" role="alert">{{error}}</p>
  </section>
</template>
<style scoped>
.personal-confirmations { margin-block: .5rem; }
.personal-confirmations dl {display:grid;grid-template-columns:max-content max-content;gap:.2rem 1rem;margin-block:.5rem;}
.personal-confirmations dd {margin:0;font-variant-numeric:tabular-nums;}
</style>
