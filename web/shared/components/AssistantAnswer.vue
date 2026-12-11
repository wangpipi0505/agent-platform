<script setup lang="ts">
import { useTemplateRef, watchEffect } from "vue";
import { renderAssistantAnswer, type AnswerReader } from "../answer-html";
import "../assistant-answer.css";

const props = defineProps<{ text: string; streaming?: boolean; technicalNames?: readonly string[]; reader?: AnswerReader }>();
const answer = useTemplateRef<HTMLDivElement>("answer");
watchEffect(() => {
  if (answer.value) renderAssistantAnswer(answer.value, props.text, { streaming: props.streaming, technicalNames: props.technicalNames, reader:props.reader });
}, { flush: "post" });
</script>
<template>
  <div ref="answer" class="answer assistant-answer" />
</template>
