<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from "vue";
import PageHeader from "../../PageHeader.vue";
import PageError from "../../PageError.vue";
import DataPage from "../../../../shared/components/DataPage.vue";
import EmptyState from "../../../../shared/components/EmptyState.vue";
import StatusTag from "../../../../shared/components/StatusTag.vue";
import SchemaForm from "../../../../shared/components/SchemaForm.vue";
import { usePageOperation, usePageTitle } from "../../usePageOperation";
import { integrationClient } from "../../../../shared/api";
import { dictValue } from "../../../../shared/dict";
import {
  actionError,
  nextRequestId,
  parseApplications,
  parseExperiences,
  type ApplicationOption,
  type ExperienceView,
} from "./integration-console";

// F3-4 集成控制台嵌入模式（前端稿 §5.7）：embedded 时 appCode 取控制台页头的共享上下文
// （路由 query 持久），页头与智能体选择器由控制台承载；缺省 standalone 行为不变
// （回归锚 tests/configuration-pages.check.ts 直接挂载本组件）。
// U11：面板挂 DataPage 四段模型；体验草稿 5 个 JSON 字段（能力说明/推荐问法/输入呈现/
// 结果呈现/帮助引用）改 SchemaForm 结构化录入——载荷与旧 JSON.parse 逐字段等价，
// 「源码」切换保留 JSON 兜底（U11-11/12）。
const props = defineProps<{ embedded?: boolean; appCode?: string }>();
if (!props.embedded) usePageTitle(() => "体验编辑");
const { auth, api, busy, error, trace, operation, success } = usePageOperation();
const client = integrationClient(api);
const applications = ref<ApplicationOption[]>([]);
const localAppCode = ref("");
const appCode = computed({
  get: () => (props.embedded ? props.appCode || "" : localAppCode.value),
  set: (value) => { localAppCode.value = value; },
});
const experience = ref<ExperienceView | null>(null);
// JSON 结构化字段一律 unknown（与旧 parseJson() 返回类型一致——源码模式可回填任意 JSON）。
const draft = reactive({
  title: "",
  welcomeText: "",
  capabilityDescriptions: [] as unknown,
  promptRefs: [] as unknown,
  inputPresentation: {} as unknown,
  resultPresentation: {} as unknown,
  helpRefs: [] as unknown,
});
const isDraft = computed(() => experience.value?.status === "DRAFT");

// 字段 Schema（contracts/configuration-profile.md §AssistantExperience：能力说明=
// {code,label,description?…} 对象数组；推荐问法={ref,title,version?…} 对象数组；
// 呈现=自由对象；帮助引用=字符串数组。不设 required/additionalProperties:false——
// 提交强校验仍在服务端，与旧流程一致）。
const capabilitySchema = {
  type: "array",
  items: {
    type: "object",
    properties: {
      code: { type: "string" },
      label: { type: "string" },
      description: { type: "string" },
    },
  },
};
const promptRefsSchema = {
  type: "array",
  items: {
    type: "object",
    properties: {
      ref: { type: "string" },
      title: { type: "string" },
      version: { type: "integer", minimum: 1 },
    },
  },
};
const presentationSchema = { type: "object" };
const helpRefsSchema = { type: "array", items: { type: "string" } };

function fill(view: ExperienceView) {
  const revision = view.revisions.at(-1);
  if (!revision) return;
  draft.title = revision.title;
  draft.welcomeText = revision.welcomeText;
  draft.capabilityDescriptions = [...(revision.capabilityDescriptions ?? [])];
  draft.promptRefs = [...(revision.promptRefs ?? [])];
  draft.inputPresentation = { ...(revision.inputPresentation ?? {}) };
  draft.resultPresentation = { ...(revision.resultPresentation ?? {}) };
  draft.helpRefs = [...(revision.helpRefs ?? [])];
}

function resetDraft() {
  Object.assign(draft, {
    title: "", welcomeText: "",
    capabilityDescriptions: [], promptRefs: [],
    inputPresentation: {}, resultPresentation: {}, helpRefs: [],
  });
}

async function readExperience(code: string) {
  try {
    const view = parseExperiences(await client.experience(code), code);
    if (code !== appCode.value) return;
    experience.value = view;
    fill(view);
  } catch (failure) {
    const e = failure as { status?: number; code?: string };
    if (e.status !== 404 || e.code !== "CONFIG_REF_NOT_FOUND") throw failure;
    if (code !== appCode.value) return;
    experience.value = null;
    resetDraft();
  }
}

async function load() {
  if (busy.value || !appCode.value) return;
  await operation(() => readExperience(appCode.value));
}

async function save() {
  if (busy.value) return;
  await operation(async () => {
    if (!appCode.value) throw new Error("请先选择智能体");
    const code = appCode.value;
    const previous = experience.value;
    const body: Record<string, unknown> = {
      title: draft.title.trim(),
      welcomeText: draft.welcomeText,
      // 载荷与旧 JSON.parse(textarea) 逐字段一致：对象/数组原样提交（U11-11）。
      capabilityDescriptions: draft.capabilityDescriptions,
      promptRefs: draft.promptRefs,
      inputPresentation: draft.inputPresentation,
      resultPresentation: draft.resultPresentation,
      helpRefs: draft.helpRefs,
      requestId: nextRequestId(),
    };
    try {
      if (previous) {
        await client.reviseExperience(code, { ...body, expectedRev: previous.experienceRev });
      } else {
        await client.createExperience(code, body);
      }
    } catch (failure) {
      throw new Error(actionError(failure));
    }
    success(previous ? "已生成新体验修订；批准后配置发布才能引用" : "体验草稿已创建");
    await readExperience(code);
  });
}

async function transition(action: "approve" | "disable") {
  if (busy.value || !experience.value) return;
  await operation(async () => {
    const body = { expectedRev: experience.value!.experienceRev, requestId: nextRequestId() };
    try {
      if (action === "approve") await client.approveExperience(appCode.value, body);
      else await client.disableExperience(appCode.value, body);
    } catch (failure) {
      throw new Error(actionError(failure));
    }
    success(action === "approve" ? "体验已批准" : "体验已停用；已激活发布仍按快照运行，新激活会失败");
    await readExperience(appCode.value);
  });
}

watch(appCode, () => { experience.value = null; void load(); });
onMounted(async () => {
  if (props.embedded) { await load(); return; }
  await operation(async () => {
    applications.value = parseApplications(await client.applications());
    if (!appCode.value && applications.value.length) appCode.value = applications.value[0].code;
  });
  await load();
});
</script>

<template>
  <!-- U11：DataPage 四段模型（D3 配置发布面板同构）；无服务端分页，total=null。 -->
  <DataPage :total="null">
    <template #header>
      <PageHeader v-if="!embedded" title="体验编辑" subtitle="编辑欢迎语、能力说明、推荐问法与呈现方式；选择模板只生成可编辑输入，不自动执行。" :busy="busy" @refresh="load" />
    </template>
    <template #error>
      <PageError :error="error" :trace="trace" />
    </template>
    <template #filters>
      <el-select v-if="!embedded" v-model="appCode" placeholder="选择智能体" :disabled="busy" aria-label="选择智能体" style="max-width: 20rem">
        <el-option v-for="application in applications" :key="application.code" :label="`${application.name}（${application.code}）`" :value="application.code" />
      </el-select>
      <template v-if="experience">
        <StatusTag domain="integration.status" :value="experience.status" />
        <span class="muted">修订 {{ experience.experienceRev }} · 创建者 {{ experience.revisions.at(-1)?.createdBy || "未记录" }} · 批准者 {{ experience.revisions.at(-1)?.approvedBy || "未记录" }} · 更新 {{ experience.updatedAt || experience.createdAt }}</span>
      </template>
    </template>
    <EmptyState
      v-if="!appCode"
      variant="filtered"
      description="请先选择智能体；选择后加载其体验配置。"
      action-text=""
    />
    <div v-else class="page-scroll">
      <div class="grid">
        <section v-if="experience" class="panel" aria-label="当前体验">
          <h2>当前修订 {{ experience.experienceRev }}</h2>
          <p class="muted">校验摘要 {{ experience.revisions.at(-1)?.declarationSha256 || "—" }}</p>
          <h3>{{ experience.revisions.at(-1)?.title }}</h3>
          <p class="welcome">{{ experience.revisions.at(-1)?.welcomeText }}</p>
          <div v-if="auth.can('admin')" class="actions">
            <el-button type="primary" :disabled="busy || experience.status === 'APPROVED'" @click="transition('approve')">批准</el-button>
            <el-button :disabled="busy || experience.status === 'DISABLED'" @click="transition('disable')">停用</el-button>
          </div>
        </section>
        <section class="panel" aria-label="体验草稿">
          <h2>{{ !experience ? "创建体验草稿" : isDraft ? "继续编辑草稿" : "复制当前修订为新草稿" }}</h2>
          <el-form label-position="top">
            <el-form-item label="标题"><el-input v-model="draft.title" maxlength="128" /></el-form-item>
            <el-form-item label="欢迎语"><el-input v-model="draft.welcomeText" type="textarea" :rows="3" maxlength="2048" show-word-limit /></el-form-item>
            <el-form-item label="能力说明">
              <SchemaForm v-model="draft.capabilityDescriptions" :schema="capabilitySchema" label="能力说明" root-hint="每项 {code, label, description?}；只描述已发布并核对过能力，不宣传未交付功能。" />
            </el-form-item>
            <el-form-item label="推荐问法">
              <SchemaForm v-model="draft.promptRefs" :schema="promptRefsSchema" label="推荐问法" root-hint="每项 {ref, title, version?}；ref 引用既有提示词模板版本，不复制正文。" />
            </el-form-item>
            <el-form-item label="输入呈现">
              <SchemaForm v-model="draft.inputPresentation" :schema="presentationSchema" label="输入呈现" />
            </el-form-item>
            <el-form-item label="结果呈现">
              <SchemaForm v-model="draft.resultPresentation" :schema="presentationSchema" label="结果呈现" />
            </el-form-item>
            <el-form-item label="帮助引用">
              <SchemaForm v-model="draft.helpRefs" :schema="helpRefsSchema" label="帮助引用" root-hint="帮助页标识字符串列表。" />
            </el-form-item>
            <el-button type="primary" :disabled="busy || !auth.can('admin') || experience?.status === 'DISABLED'" @click="save">{{ !experience ? "创建体验草稿" : isDraft ? "保存修订" : "保存为新草稿" }}</el-button>
          </el-form>
        </section>
      </div>
    </div>
  </DataPage>
</template>

<style scoped>
/* U11：DataPage 四段模型——两栏主体挂 .page-scroll（非表格内容既有模式）。 */
.page-scroll { height: 100%; overflow-y: auto; min-height: 0; }
.grid { display: grid; grid-template-columns: minmax(280px, 1fr) minmax(360px, 1.4fr); gap: 16px; }
.panel { border: 1px solid var(--el-border-color); border-radius: 8px; padding: 16px; min-width: 0; }
.welcome { white-space: pre-wrap; }
.actions { display: flex; gap: 8px; margin-top: 12px; }
.muted { color: var(--el-text-color-secondary); }
</style>
