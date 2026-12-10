<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from "vue";
import { readDraft, writeDraft } from "../drafts";

/**
 * Wizard（U07）：注册向导外壳。
 *
 * - el-steps 步骤指示 + 上一步/下一步/完成导航（步骤推进与字段级校验由宿主页驱动，
 *   字段级 rules 落在各步骤的 el-form-item 上，废弃「throw 一条红字」）；
 * - localStorage 草稿自动保存/恢复（复用 shared/drafts.ts，含步骤位置）；
 *   恢复/放弃草稿都有显式入口；完成或放弃后 clearDraft()；
 * - 宿主以 v-model:step 绑定步骤；<slot> 渲染当前步骤内容（外层提供 el-form 上下文）；
 *   完成前 checklist 汇总页由宿主作为最后一个步骤的插槽内容提供。
 */
export interface WizardStepDef {
  key: string;
  title: string;
  description?: string;
}

const props = withDefaults(
  defineProps<{
    steps: WizardStepDef[];
    step: number;
    /** 向导值（草稿持久化内容）。 */
    modelValue: unknown;
    draftKey?: string;
    draftRev?: number;
    finishText?: string;
    busy?: boolean;
  }>(),
  { finishText: "确认提交", busy: false },
);

const emit = defineEmits<{
  "update:step": [step: number];
  next: [];
  prev: [];
  finish: [];
  /** 恢复草稿：宿主负责把 payload.value / payload.step 应用回自身状态。 */
  restore: [payload: { value: unknown; step: number }];
}>();

interface WizardDraft {
  value: unknown;
  step: number;
}

const initialSnapshot = JSON.stringify(props.modelValue ?? null);
const pendingDraft = ref<WizardDraft | null>(null);

onMounted(() => {
  if (!props.draftKey) return;
  const restored = readDraft(props.draftKey, props.draftRev ?? 1) as WizardDraft | null;
  // 草稿只在确有内容或离开过第一步时才算"未提交编辑"，空向导不提示恢复。
  if (restored && (restored.step > 0 || JSON.stringify(restored.value ?? null) !== initialSnapshot)) {
    pendingDraft.value = restored;
  }
});

watch(
  () => [props.modelValue, props.step] as const,
  ([value, step]) => {
    if (!props.draftKey) return;
    try {
      writeDraft(props.draftKey, props.draftRev ?? 1, { value, step });
    } catch {
      // 草稿空间不足不阻塞录入；保存时由宿主侧报错。
    }
  },
  { deep: true },
);

function discardDraft() {
  if (props.draftKey) localStorage.removeItem("draft:" + props.draftKey);
  pendingDraft.value = null;
}

function applyDraft() {
  if (!pendingDraft.value) return;
  emit("restore", { value: pendingDraft.value.value, step: pendingDraft.value.step });
  pendingDraft.value = null;
}

/** 完成提交或显式放弃后调用：清空草稿并隐藏恢复条。 */
function clearDraft() {
  discardDraft();
}

defineExpose({ clearDraft, pendingDraft });

onBeforeUnmount(() => {
  // 卸载不丢草稿：草稿生命周期由完成/放弃显式管理（刷新页面后仍可恢复）。
});
</script>

<template>
  <div class="wizard-shell" data-test="wizard-shell">
    <el-steps :active="step" finish-status="success" align-center class="wizard-steps">
      <el-step v-for="def in steps" :key="def.key" :title="def.title" :description="def.description" />
    </el-steps>
    <div v-if="pendingDraft" class="wizard-draft" role="status" data-test="wizard-draft-bar">
      <span>发现未提交的向导草稿（共 {{ steps.length }} 步，恢复后定位到第 {{ pendingDraft.step + 1 }} 步）。</span>
      <el-button type="primary" @click="applyDraft">恢复草稿</el-button>
      <el-button text @click="discardDraft">放弃草稿</el-button>
    </div>
    <el-form :model="modelValue" label-position="top" class="wizard-body">
      <slot />
    </el-form>
    <div class="wizard-nav">
      <el-button :disabled="step === 0" @click="emit('prev')">上一步</el-button>
      <el-button v-if="step < steps.length - 1" @click="emit('next')">下一步</el-button>
      <el-button v-else type="primary" :loading="busy" @click="emit('finish')">{{ finishText }}</el-button>
    </div>
  </div>
</template>

<style scoped>
/* U09（U07 遗留收口，台账记录 160）：向导弹层限高视口内——技能注册向导实测弹层总高
   1118px 超出 800/900 视口。壳体改 flex 列并 max-height 封顶（预算=视口高-弹窗头/
   边距/注册方式切换行），步骤条、草稿条、底部导航钉住，表单体（.wizard-body）成为
   唯一内部滚动点——弹窗不再整体溢出视口（U09-01「向导步」抽样判据）。
   消费方：SkillWizard（技能注册弹窗）与 QuickBuildWizard（快速构建弹窗），行为一致。 */
.wizard-shell {
  width: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  max-height: calc(100dvh - 21rem);
}
.wizard-steps {
  flex-shrink: 0;
  margin-bottom: var(--sp-4, 1rem);
}
.wizard-draft {
  flex-shrink: 0;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--sp-2, 0.5rem);
  border: 1px solid color-mix(in srgb, var(--el-color-primary) 35%, transparent);
  background: color-mix(in srgb, var(--el-color-primary) 8%, var(--surface, #fff));
  border-radius: var(--radius, 6px);
  padding: var(--sp-2, 0.5rem) var(--sp-3, 0.75rem);
  margin-bottom: var(--sp-3, 0.75rem);
}
.wizard-body {
  flex: 1;
  min-height: 12rem;
  overflow-y: auto;
}
.wizard-nav {
  flex-shrink: 0;
  display: flex;
  justify-content: flex-end;
  gap: var(--sp-2, 0.5rem);
  border-top: 1px solid var(--line, #dcdfe6);
  padding-top: var(--sp-3, 0.75rem);
  margin-top: var(--sp-3, 0.75rem);
}
</style>
