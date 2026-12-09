<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { dictErrorSummary } from "../dict";
import CodeViewer from "../CodeViewer.vue";

// U11（卡面 §2.1 / 方案 §4 ErrorBanner 行）：页头下吸顶错误条——按 v1.2 §4 规格重做。
// 与 ErrorMessage（toast，成功/轻提示继续走它）的分工：本组件是"持久错误位"——
// 操作失败后横幅钉在页头下（position:sticky），长页滚动到底仍可见；主文案=中文人话
// （经 dictErrorSummary：已知错误码给"做什么能解决"处置文案），错误码/原始报文/
// traceId 收进「详情」折叠（编码与交付规范 §2.3），traceId 一键复制；刷新重载后
// 错误态随组件销毁，不持久化——不存在"刷新后仍误报"。
const props = defineProps<{
  /** 原始错误串（可含 "CODE: 文本" 结构；空/undefined 不渲染）。 */
  error?: string;
  /** 追踪编号（traceId/请求号），收进详情折叠并支持复制。 */
  trace?: string;
}>();

const open = ref(false);
watch(
  () => props.error,
  () => {
    open.value = false; // 新错误重新折叠，主文案先行
  },
);

// 主文案=中文处置建议；detail=错误码+原始文本（进折叠）。
const summary = computed(() => dictErrorSummary(props.error));

/** 原始错误全文（尽力 JSON 美化，失败原样），详情折叠里用 CodeViewer 只读展示。 */
const rawText = computed(() => {
  const text = (props.error ?? "").trim();
  if (!text) return "";
  try {
    return JSON.stringify(JSON.parse(text), null, 2);
  } catch {
    return text;
  }
});

const hasDetail = computed(() => Boolean(props.trace || summary.value.detail || rawText.value));

async function copyTrace() {
  if (!props.trace) return;
  navigator.clipboard?.writeText(props.trace).then(
    () => ElMessage.success("已复制追踪编号"),
    () => ElMessage.error("复制失败，请手动选择复制"),
  );
}
</script>

<template>
  <div
    v-if="error"
    class="error-banner"
    role="alert"
    data-testid="error-banner"
    :data-error-banner-open="open ? 'true' : 'false'"
  >
    <div class="error-banner-row">
      <svg
        class="error-banner-icon"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        stroke-width="1.7"
        stroke-linecap="round"
        stroke-linejoin="round"
        aria-hidden="true"
      >
        <circle cx="12" cy="12" r="9" />
        <path d="M12 7.5v5.5" />
        <circle cx="12" cy="16.4" r="0.6" fill="currentColor" stroke="none" />
      </svg>
      <p class="error-banner-text">{{ summary.main }}</p>
      <span class="error-banner-ops">
        <el-button v-if="trace" text size="small" class="error-banner-copy" @click="copyTrace"
          >复制追踪编号</el-button
        >
        <el-button v-if="hasDetail" text size="small" :aria-expanded="open" @click="open = !open">{{
          open ? "收起详情" : "详情"
        }}</el-button>
      </span>
    </div>
    <div v-if="open && hasDetail" class="error-banner-detail">
      <p v-if="trace" class="error-banner-trace">
        <span class="error-banner-trace-label">追踪编号</span>
        <code class="error-banner-trace-value">{{ trace }}</code>
      </p>
      <p v-if="summary.detail" class="error-banner-code">{{ summary.detail }}</p>
      <CodeViewer v-if="rawText" :content="rawText" />
    </div>
  </div>
</template>

<style scoped>
/* 吸顶：贴最近滚动容器顶端（样板页=页头下 .page-scroll / DataPage 滚动体；
   长页滚动到底错误条仍在视口内）。z-index 高于普通面板、低于弹层。 */
.error-banner {
  position: sticky;
  top: 0;
  z-index: 30;
  border: 1px solid color-mix(in srgb, var(--st-fail, #f87171) 45%, transparent);
  background: color-mix(in srgb, var(--st-fail, #f87171) 10%, var(--surface, #0f1623));
  border-radius: var(--radius, 6px);
  padding: var(--sp-2, 0.5rem) var(--sp-3, 0.75rem);
  margin-bottom: var(--sp-3, 0.75rem);
}
.error-banner-row {
  display: flex;
  align-items: flex-start;
  gap: var(--sp-2, 0.5rem);
}
.error-banner-icon {
  width: 1.25rem;
  height: 1.25rem;
  flex: none;
  color: var(--st-fail-text, #fca5a5);
  margin-top: 0.1rem;
}
.error-banner-text {
  margin: 0;
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
  color: var(--st-fail-text, #fca5a5);
  line-height: 1.55;
}
.error-banner-ops {
  flex: none;
  display: inline-flex;
  align-items: center;
}
.error-banner-detail {
  margin-top: var(--sp-2, 0.5rem);
  padding-top: var(--sp-2, 0.5rem);
  border-top: 1px dashed color-mix(in srgb, var(--st-fail, #f87171) 35%, transparent);
  display: grid;
  gap: var(--sp-2, 0.5rem);
  min-width: 0;
}
.error-banner-trace {
  margin: 0;
  display: flex;
  align-items: baseline;
  gap: var(--sp-2, 0.5rem);
  flex-wrap: wrap;
}
.error-banner-trace-label {
  color: var(--muted, #94a3b8);
  font-size: var(--text-meta, 13px);
  flex: none;
}
.error-banner-trace-value {
  font-family: var(--font-mono, monospace);
  font-size: var(--text-meta, 13px);
  overflow-wrap: anywhere;
}
.error-banner-code {
  margin: 0;
  color: var(--st-fail-text, #fca5a5);
  font-size: var(--text-meta, 13px);
  overflow-wrap: anywhere;
}
</style>
