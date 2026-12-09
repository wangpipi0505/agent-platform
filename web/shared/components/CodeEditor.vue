<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from "vue";
import { EditorView, basicSetup } from "codemirror";
import { EditorState } from "@codemirror/state";

/**
 * 可编辑 CodeMirror 源码编辑器（U07 SchemaForm「源码」模式的载体）。
 * 与只读的 shared/CodeViewer.vue 同一套主题令牌；差异：可编辑 + v-model 双向 +
 * selectLine 定位（校验错误行）。
 */
const props = defineProps<{ content: string }>();
const emit = defineEmits<{ "update:content": [text: string] }>();
const host = ref<HTMLElement>();
let view: EditorView | undefined;
let applying = false;

function theme() {
  // 与 CodeViewer.vue 的暗色主题一致；可编辑仅去掉 readOnly 扩展。
  return EditorView.theme(
    {
      "&": {
        backgroundColor: "var(--surface-2)",
        color: "var(--ink)",
        fontSize: "var(--text-meta)",
        border: "1px solid var(--line)",
        borderRadius: "6px",
      },
      ".cm-scroller": { maxHeight: "40vh", overflow: "auto", fontFamily: "Consolas, monospace" },
      ".cm-gutters": { backgroundColor: "var(--surface)", color: "var(--muted)", border: "none" },
      ".cm-activeLine": { backgroundColor: "rgba(14, 165, 233, 0.08)" },
      ".cm-activeLineGutter": { backgroundColor: "rgba(14, 165, 233, 0.12)" },
      "&.cm-focused": { outline: "none" },
      ".cm-selectionBackground, &.cm-focused .cm-selectionBackground": {
        backgroundColor: "rgba(14, 165, 233, 0.25) !important",
      },
      ".cm-cursor": { borderLeftColor: "#38bdf8" },
    },
    { dark: true },
  );
}

onMounted(() => {
  view = new EditorView({
    doc: props.content,
    parent: host.value,
    extensions: [
      basicSetup,
      EditorView.updateListener.of((update) => {
        if (update.docChanged && !applying) emit("update:content", update.state.doc.toString());
      }),
      theme(),
    ],
  });
});

watch(
  () => props.content,
  (text) => {
    if (!view) return;
    const current = view.state.doc.toString();
    if (current === text) return;
    applying = true;
    view.dispatch({ changes: { from: 0, to: view.state.doc.length, insert: text } });
    applying = false;
  },
);

onBeforeUnmount(() => view?.destroy());

/** 校验错误行定位：选中该行并滚动到位（U07-03）。 */
function selectLine(line: number) {
  if (!view) return;
  const doc = view.state.doc;
  const target = Math.max(1, Math.min(line, doc.lines));
  const info = doc.line(target);
  view.dispatch({
    selection: { anchor: info.from, head: info.to },
    scrollIntoView: true,
    effects: EditorView.scrollIntoView(info.from, { y: "center" }),
  });
  view.focus();
}

defineExpose({ selectLine });
</script>
<template>
  <div ref="host" class="code-editor" />
</template>
<style scoped>
.code-editor {
  width: 100%;
  text-align: left;
}
</style>
