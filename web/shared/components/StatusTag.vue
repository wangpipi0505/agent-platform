<script setup lang="ts">
import { computed } from "vue";
import { dictValue } from "../dict";

// U16（台账 v1.185）：StatusTag——6px 色点 + 中文文字双通道状态标签。
// 语义色复用 tokens.css 的 .status 五对语义 token（ok/fail/run/suspend/wait，含 -text，
// 已做对比度校准）；RUNNING 态色点脉冲动画 1.6s，prefers-reduced-motion 时静止；
// 未知态用中性灰样式不猜色（判据 U16-05）。文案一律经 shared/dict 取中文，
// 漏配兜底显示原值 + console.warn（dict 层负责）。

type Tone = "ok" | "fail" | "run" | "suspend" | "wait";

const props = withDefaults(
  defineProps<{
    /** 字典域（如 "run.status"、"task.state"、"app.status"），经 dict 取中文标签 */
    domain?: string;
    /** 原始枚举值（漏配时原样展示） */
    value?: string;
    /** 覆盖标签（可选：调用方已有中文标签时使用，色点仍按值定） */
    label?: string;
    /** 悬浮说明（可选；缺省用字典 title） */
    title?: string;
  }>(),
  { domain: "", value: "", label: "", title: "" },
);

// 语义色调映射：先按 "域.值" 精确匹配，再按裸值兜底；都未登记 → 中性灰不猜色。
const TONE_BY_KEY: Record<string, Tone> = {
  // 成功/生效
  "run.status.SUCCEEDED": "ok", "task.state.SUCCEEDED": "ok", "report.status.SUCCEEDED": "ok",
  "report.status.ACCEPTED": "ok", "report.result.PASS": "ok", "report.result.OUTPUT_MISMATCH": "fail",
  "skill.status.PUBLISHED": "ok", "skill.status.ACTIVE": "ok", "skill.status.ENABLED": "ok",
  "app.status.PUBLISHED": "ok", "approval.status.APPROVED": "ok",
  "release.status.ACTIVE": "ok", "integration.status.APPROVED": "ok", "integration.status.ACTIVE": "ok",
  "step.verified.RECEIVED": "ok",
  // 失败/拒绝
  "run.status.FAILED": "fail", "run.status.ERROR": "fail", "task.state.FAILED": "fail",
  "report.status.FAILED": "fail", "report.status.ERROR": "fail", "report.status.REJECTED": "fail",
  "report.result.ERROR": "fail",
  "approval.status.REJECTED": "fail", "integration.status.REJECTED": "fail",
  "step.verified.UNRECEIVED": "fail",
  "audit.type.MODEL_DISPATCH_FAILED": "fail", "audit.type.NODE_FAILED": "fail",
  "audit.type.INTEGRATION_PATH_FORBIDDEN": "fail",
  // 运行中（脉冲）
  "run.status.RUNNING": "run", "task.state.RUNNING": "run", "task.state.PLANNING": "run",
  "report.status.RUNNING": "run",
  "audit.type.RUN_STARTED": "run", "audit.type.MODEL_DISPATCHED": "run",
  // 悬置/等待动作（amber）
  "run.status.WAITING_APPROVAL": "suspend", "run.status.WAITING_EXTERNAL": "suspend",
  "run.status.WAITING_STEP": "suspend",
  "task.state.WAITING_APPROVAL": "suspend", "task.state.WAITING_EXTERNAL": "suspend",
  "task.state.WAITING_DEPENDENCIES": "suspend", "task.state.WAITING_RECONCILIATION": "suspend",
  "task.state.NEEDS_INPUT": "suspend", "task.state.PLAN_READY": "suspend",
  "report.status.WAITING_APPROVAL": "suspend", "report.status.WAITING_EXTERNAL": "suspend",
  "report.status.WAITING_STEP": "suspend",
  "approval.status.PENDING": "suspend", "integration.status.PENDING": "suspend",
  "release.status.APPROVED": "suspend",
  // 等待/中性终态（gray-blue）
  "run.status.PENDING": "wait", "run.status.QUEUED": "wait", "task.state.QUEUED": "wait",
  "task.state.ACCEPTED": "wait", "report.status.PENDING": "wait", "report.status.CREATED": "wait",
  "report.status.READY": "wait",
  "skill.status.DRAFT": "wait", "app.status.DRAFT": "wait", "integration.status.DRAFT": "wait",
  "skill.status.DISABLED": "wait", "skill.status.ARCHIVED": "wait", "skill.status.DEPRECATED": "wait",
  "skill.status.SUPERSEDED": "wait", "app.status.DISABLED": "wait", "app.status.ARCHIVED": "wait",
  "app.status.DEPRECATED": "wait", "app.status.SUPERSEDED": "wait",
  "release.status.PENDING": "wait", "release.status.DISABLED": "wait", "release.status.ARCHIVED": "wait",
  "integration.status.DISABLED": "wait",
  "run.status.CANCELLED": "wait", "task.state.CANCELLED": "wait", "report.status.CANCELLED": "wait",
  "approval.status.CANCELLED": "wait", "approval.status.EXPIRED": "wait",
  "step.verified.UNKNOWN": "wait", "run.status.DISABLED": "wait",
};
const TONE_BY_VALUE: Record<string, Tone> = {
  SUCCEEDED: "ok", PUBLISHED: "ok", PASS: "ok", ACTIVE: "ok", ENABLED: "ok", APPROVED: "ok",
  FAILED: "fail", ERROR: "fail", REJECTED: "fail",
  RUNNING: "run", PLANNING: "run",
  WAITING_APPROVAL: "suspend", WAITING_EXTERNAL: "suspend", WAITING_STEP: "suspend",
  WAITING_DEPENDENCIES: "suspend", WAITING_RECONCILIATION: "suspend", NEEDS_INPUT: "suspend",
  PLAN_READY: "suspend", PENDING: "wait", QUEUED: "wait", CREATED: "wait", DRAFT: "wait",
  DISABLED: "wait", ARCHIVED: "wait", DEPRECATED: "wait", SUPERSEDED: "wait", CANCELLED: "wait",
};

const tone = computed<Tone | "neutral">(() => {
  const key = `${props.domain}.${props.value}`;
  return TONE_BY_KEY[key] ?? TONE_BY_VALUE[props.value] ?? "neutral";
});
const text = computed(() => props.label || dictValue(props.domain, props.value, props.value || "—"));
const tip = computed(() => props.title || undefined);
/** RUNNING/规划等运行态：色点脉冲（reduced-motion 时由 CSS 关闭）。 */
const pulsing = computed(() => tone.value === "run");
</script>

<template>
  <span class="status-tag" :class="`is-${tone}`" :title="tip" data-status-tag>
    <i class="status-tag-dot" :class="{ 'is-pulsing': pulsing }" aria-hidden="true" />
    <span class="status-tag-text">{{ text }}</span>
  </span>
</template>

<style scoped>
/* 双通道之一：6px 色点（语义色 tokens --st-*，暗主题/亮主题自动跟随）。 */
.status-tag {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
  font-size: var(--text-meta);
  line-height: 1.4;
  min-width: 0;
}
.status-tag-dot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: currentColor;
  flex: none;
}
/* 通道之二：中文文字（颜色与色点同源，均取 -text 亮色保证暗底对比度）。 */
.status-tag-text {
  overflow: hidden;
  text-overflow: ellipsis;
}
.is-ok { color: var(--st-ok-text); }
.is-fail { color: var(--st-fail-text); }
.is-run { color: var(--st-run-text); }
.is-suspend { color: var(--st-suspend-text); font-weight: 600; }
.is-wait { color: var(--st-wait-text); }
/* 未知态：中性灰（muted），不猜色——漏配由 dict 层 console.warn 暴露。 */
.is-neutral { color: var(--muted); }
/* RUNNING 态色点脉冲：1.6s 循环呼吸；系统声明减少动效时静止（判据 U16-05/规范）。 */
.status-tag-dot.is-pulsing {
  animation: status-tag-pulse 1.6s ease-in-out infinite;
}
@keyframes status-tag-pulse {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.45; transform: scale(0.8); }
}
@media (prefers-reduced-motion: reduce) {
  .status-tag-dot.is-pulsing {
    animation: none;
  }
}
</style>
