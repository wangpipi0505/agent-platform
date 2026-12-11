<script setup lang="ts">
import {ref,watch} from "vue";
import {useApi} from "../api";
import {verifiedReplay} from "../history-query";
const props=defineProps<{session:string; run:string; disabled?:boolean}>();
const emit=defineEmits<{requery:[]}>();
const allowed=ref(false);
const api=useApi();
watch(()=>[props.session,props.run] as const, async ([session,run],_,cleanup)=>{
  allowed.value=false;
  if (!/^r_[a-f0-9]{32}$/.test(run) || !session) return;
  const controller=new AbortController();
  cleanup(()=>controller.abort());
  try {
    const result=await api("/v1/runs/"+encodeURIComponent(run),"GET",undefined,controller.signal);
    if (!controller.signal.aborted) allowed.value=verifiedReplay(result,session,run);
  } catch { /* Reading the permission is optional. */ }
},{immediate:true});
</script>
<template><button v-if="allowed" type="button" :disabled="disabled" @click="emit('requery')">重新查询</button></template>
