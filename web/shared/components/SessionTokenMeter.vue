<script setup lang="ts">
import {onMounted, onBeforeUnmount, ref, watchEffect} from "vue";
import {combinedSignal, useApi, useAuth} from "../api";
import {mountTokenMeter} from "../session-token-meter";
import "../session-token-meter.css";

const props = withDefaults(defineProps<{app: string; session: string; active: boolean; visible?: boolean}>(), {visible:true});
const host = ref<HTMLElement>();
const auth = useAuth();
const api = useApi();
let dispose: (() => void) | undefined;

onMounted(() => {
  const meter = mountTokenMeter(host.value!, (path, signal) =>
    api(path, "GET", undefined, combinedSignal(signal, auth.snapshot().signal)));
  let generation = auth.generation;
  const stop = watchEffect(() => {
    if (generation !== auth.generation) {
      generation = auth.generation;
      meter.stop();
    }
    if (props.visible === false) meter.stop();
    else meter.select(props.app, props.session, props.active);
  }, {flush:"sync"});
  dispose = () => { stop(); meter.stop(); };
});
onBeforeUnmount(() => dispose?.());
</script>
<template><div ref="host" class="token-meter-host" /></template>
