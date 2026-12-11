<script setup lang="ts">
import { assistantIconPaths } from "../assistant-icons";
defineProps<{name:keyof typeof assistantIconPaths}>();
</script>
<template>
  <svg width="18" height="18" viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path :d="assistantIconPaths[name]"/></svg>
</template>
