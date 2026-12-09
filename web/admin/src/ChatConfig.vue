<script setup lang="ts">
import { ref, computed, onMounted, watch } from "vue";
import { readDraft, writeDraft } from "../../shared/drafts";
import { createApi, useApi, useAuth } from "../../shared/api";
import { dict, dictValue } from "../../shared/dict";
import SkillReferencePicker from "./SkillReferencePicker.vue";
import OntologyPicker from './OntologyPicker.vue';
const props = defineProps<{
  config: any;
  appCode?: string;
  bizCategory?: string;
  draftKey?: string;
  draftRev?: number;
  /** D4（U16-04）：宿主保存的服务端契约错误（主文案/错误码/追踪编号/原始报文），走错误折叠呈现 */
  saveError?: SaveContractError | null;
}>();
const emit = defineEmits<{ save: [config: any] }>();
const auth = useAuth();
const api = useApi();
const value = ref(JSON.parse(JSON.stringify(props.config || {})));
const recoverable = ref(readDraft(props.draftKey, props.draftRev));
// U16（判据 U16-04）：错误呈现主文案=中文处置建议，错误码/原始报文收进"详情"折叠——
// error 统一存 {main, detail} 结构，渲染走 error-collapse 轻量详情折叠（不再直出错误码）。
// D4：扩展到服务端保存契约错误——宿主保存失败时经 save-error 传入（不再全局 toast），
// 与本地解析/加载错误共用同一折叠模式；traceId 只进详情折叠，不进主文案。
interface SaveContractError {
  message: string;
  code?: string;
  traceId?: string;
  raw?: string;
}
const error = ref<{ main: string; detail?: string }>({ main: "" });
// D4：折叠呈现的统一视图——服务端保存错误优先（最新一次保存的结果），其次本地解析/加载错误。
const errorMain = computed(() => props.saveError?.message || error.value.main);
const errorDetail = computed(() => {
  const save = props.saveError;
  if (save) {
    const lines = [
      save.code ? `错误码：${save.code}` : "",
      save.traceId ? `追踪编号：${save.traceId}` : "",
      save.raw ? `服务端信息：${save.raw}` : "",
    ].filter(Boolean);
    return lines.length ? lines.join("\n") : undefined;
  }
  return error.value.detail;
});
watch(
  value,
  (v) => {
    if (props.draftKey)
      try {
        writeDraft(props.draftKey, props.draftRev!, v);
      } catch {
        error.value = { main: "本地草稿空间不足，请及时保存配置" };
      }
  },
  { deep: true },
);
watch(
  () => props.draftRev,
  () => {
    if (props.draftKey) localStorage.removeItem("draft:" + props.draftKey);
    recoverable.value = null;
  },
);
const models = ref<any[]>([]);
const templates = ref<any[]>([]);
const skills = ref<any[]>([]);
const advanced = ref(JSON.stringify(props.config || {}, null, 2));
const showAdvanced = ref(false);
function applyConfig(source: any) {
  value.value = JSON.parse(JSON.stringify(source || {}));
  advanced.value = JSON.stringify(source || {}, null, 2);
  value.value.modelBinding ||= {};
  value.value.promptRefs ||= [];
  value.value.skillRefs ||= [];
  value.value.guard ||= { roles: [], attributes: {} };
  value.value.requiredLabels ||= [];
}
applyConfig(props.config);
// 壳层先挂空的 app 详情、再异步载入配置；只初始化一次会让表单永远为空。
// 以 draftRev 或配置对象变化为准重建，避免覆盖用户正在编辑但尚未保存的内容。
watch(
  () => [props.draftRev, props.config] as const,
  () => applyConfig(props.config),
);
onMounted(async () => {
  try {
    const results = await Promise.allSettled([
      api("/admin/model-entries"),
      api("/admin/prompt-templates"),
      api("/admin/skills"),
    ]);
    const failures: string[] = [];
    for (const [i, r] of results.entries()) {
      if (r.status === "fulfilled") [models, templates, skills][i].value = r.value;
      else failures.push(String(r.reason?.message ?? r.reason ?? ""));
    }
    if (failures.length)
      error.value = {
        main: "配置选项加载失败，部分下拉选项可能缺失：请刷新页面重试。",
        detail: failures.join("；"),
      };
  } catch (e: any) {
    error.value = { main: "配置选项加载失败，请刷新页面重试。", detail: e?.message };
  }
});
function save() {
  try {
    emit("save", showAdvanced.value ? JSON.parse(advanced.value) : value.value);
  } catch (e: any) {
    // U16：完整配置 JSON 解析失败——主文案给中文处置建议，原始报文收进详情折叠。
    error.value = {
      main: "完整配置 JSON 解析失败：请检查 JSON 格式（如多余逗号、缺少引号）后重试。",
      detail: e?.message ? String(e.message) : undefined,
    };
  }
}
function clearPromptSha(reference: { sha256?: unknown }) {
  delete reference.sha256;
}
</script>
<template>
  <div class="panel form">
    <div v-if="recoverable" class="row">
      <span>发现同一修订的未提交配置。</span
      ><el-button
        @click="
          value = recoverable;
          recoverable = null;
        "
        >恢复配置草稿</el-button
      >
    </div>
    <h2>对话配置</h2>
    <p class="muted">
      绑定模型、提示词、技能与本体。已有配置会完整保留，发布时检查引用版本。
    </p>
    <!-- U16（判据 U16-04）+D4：错误呈现=主文案中文处置建议 + "详情"折叠承载错误码/追踪编号/原始报文；
         服务端保存契约错误（宿主经 save-error 传入）与本地解析/加载错误走同一折叠模式，traceId 不进主文案。 -->
    <div v-if="errorMain" class="error-collapse" role="alert" data-test="chat-config-error">
      <p class="error-main">{{ errorMain }}</p>
      <details v-if="errorDetail" class="error-detail">
        <summary>详情</summary>
        <pre>{{ errorDetail }}</pre>
      </details>
    </div>
    <el-form label-position="left" label-width="8rem"
      ><el-form-item label="推理模型"
        ><el-select
          v-model="value.modelBinding.modelEntryId"
          clearable
          filterable
          placeholder="选择模型条目"
          ><el-option
            v-for="m in models"
            :key="m.id"
            :value="m.id"
            :label="m.displayName || m.modelName" /></el-select></el-form-item
      ><el-form-item label="提示词模板"
        ><div style="width: 100%">
          <p v-if="value.promptSource === 'TEMPLATE'" class="muted">所选模板是提示词主来源。修改编码或版本后，保存时由服务端重新固定摘要；原运行快照保持不变。</p>
          <div v-for="(p, i) in value.promptRefs" :key="i" class="row">
            <el-select v-model="p.code" filterable placeholder="选择模板" @change="clearPromptSha(p)"
              ><el-option
                v-for="t in templates"
                :key="t.code"
                :value="t.code"
                :label="t.name || t.code" /></el-select
            ><el-input-number
              v-model="p.version"
              :min="1"
              aria-label="模板版本"
              @change="clearPromptSha(p)"
            /><el-button v-if="value.promptSource !== 'TEMPLATE'" text @click="value.promptRefs.splice(i, 1)"
              >移除</el-button
            >
          </div>
          <el-button v-if="value.promptSource !== 'TEMPLATE'" @click="value.promptRefs.push({ code: '', version: 1 })"
            >添加模板</el-button
          >
        </div></el-form-item
      ><el-form-item label="关联本体"><OntologyPicker v-model="value.ontology" /></el-form-item>
      <el-form-item label="可调用技能"
        ><div style="width: 100%">
          <div v-for="(s, i) in value.skillRefs" :key="i" class="row">
            <SkillReferencePicker v-model="value.skillRefs[i]" :skills="skills" :app-code="appCode" :biz-category="bizCategory" /><el-button text @click="value.skillRefs.splice(i, 1)"
              >移除</el-button
            >
          </div>
          <el-button @click="value.skillRefs.push({ code: '' })"
            >添加技能</el-button
          >
        </div></el-form-item
      ><el-form-item v-if="value.systemPrompt" label="系统提示词">
        <div style="width:100%">
          <el-input v-model="value.systemPrompt" type="textarea" :rows="7" aria-label="系统提示词" />
          <p class="muted">明确目标解析、工具顺序、本体规则、人工确认与结果表达；演示问法可在对话页直接选用。</p>
        </div>
      </el-form-item>
      <el-form-item label="允许角色"
        ><el-select
          v-model="value.guard.roles"
          multiple
          allow-create
          filterable
          placeholder="输入角色名称并回车"
          ><el-option
            v-for="r in ['ADMIN', 'EDITOR', 'APPROVER']"
            :key="r"
            :value="r"
            :label="dictValue('role', r)" /></el-select></el-form-item
      ><el-form-item label="数据分类要求"
        ><el-select
          v-model="value.requiredLabels"
          multiple
          allow-create
          filterable
          placeholder="留空时仅允许本地数据"
          ><el-option
            v-for="l in ['LOCAL', 'INTERNAL', 'PUBLIC']"
            :key="l"
            :value="l"
            :label="dictValue('trust.label', l)" /></el-select></el-form-item
      ><div class="muted">
        所选模型的供应商信任标签必须覆盖这里的要求。云端端点通常配置为公开数据；留空时服务端只允许本地数据端点，云端调用会被拒绝。
        <!-- U16（判据 U16-04）：错误码不进主文案——收进"详情"折叠，附处置建议。
             D5（HTML 内容模型）：<details> 不得作为 <p> 子元素（Vite 启动告警），外层改 <div>。 -->
        <details class="error-code-detail">
          <summary>相关错误码</summary>
          <span class="font-mono">SYS-EGRESS-4031</span>
          （{{ dict('errcode.SYS-EGRESS-4031') }}）
        </details>
      </div></el-form
    ><el-collapse @change="advanced = JSON.stringify(value, null, 2)"
      ><el-collapse-item title="高级策略与完整配置"
        ><el-switch
          v-model="showAdvanced"
          active-text="使用完整配置编辑" /><el-input
          v-if="showAdvanced"
          v-model="advanced"
          type="textarea"
          :rows="12" /></el-collapse-item></el-collapse
    ><el-button
      type="primary"
      style="margin-top: 1rem"
      v-permission="'edit'"
      @click="save"
      >保存配置</el-button
    >
  </div>
</template>
<style scoped>
/* U16（判据 U16-04）：轻量错误呈现——主文案（中文处置建议）+ "详情"折叠（错误码/原始报文）。 */
.error-collapse {
  border: 1px solid color-mix(in srgb, var(--st-fail) 45%, transparent);
  background: color-mix(in srgb, var(--st-fail) 10%, var(--surface));
  border-radius: var(--radius);
  padding: var(--sp-3, 0.75rem);
}
.error-main {
  margin: 0;
  color: var(--st-fail-text);
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.error-detail {
  margin-top: var(--sp-2, 0.5rem);
}
.error-detail summary {
  cursor: pointer;
  color: var(--muted);
  font-size: var(--text-meta);
}
.error-detail pre {
  margin: var(--sp-2, 0.5rem) 0 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-family: var(--font-mono, monospace);
  font-size: var(--text-meta);
  color: var(--text-secondary);
}
/* 表单提示里的错误码引用：码等宽、收进折叠，不进主文案。 */
.error-code-detail summary {
  cursor: pointer;
  color: var(--muted);
}
.error-code-detail .font-mono {
  font-family: var(--font-mono, monospace);
}
</style>
