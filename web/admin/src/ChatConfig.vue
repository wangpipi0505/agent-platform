<script setup lang="ts">
import RoleModeField from "./RoleModeField.vue";
import { ref, computed, onMounted, watch } from "vue";
import { readDraft, writeDraft } from "../../shared/drafts";
import { createApi, useApi, useAuth } from "../../shared/api";
import { dict, dictValue } from "../../shared/dict";
import SchemaForm from "../../shared/components/SchemaForm.vue";
import { checkReason, readSelfCheck } from "./model-self-check-receipt";
import { roleImpact } from "./workspace-role-preview";
import TemplateEstimate from "./pages/workspace/TemplateEstimate.vue";
import { displayTime } from "./pages/resources/resource-format";
import { CHAT_CONFIG_SCHEMA } from "./chat-config-schema";
import {
  categoryCode,
  configurableSkill,
  publishedSkillVersions,
  skillInCategory,
} from "../../shared/skill-catalog";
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
const emit = defineEmits<{ save: [config: any]; dirty:[dirty:boolean] }>();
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
const showAdvanced = ref(false);
function normalized(source: any) {
  const draft = JSON.parse(JSON.stringify(source || {}));
  draft.modelBinding ||= {};
  draft.promptRefs ||= [];
  draft.skillRefs ||= [];
  draft.guard ||= { roles: [], attributes: {} };
  draft.requiredLabels ||= [];
  return draft;
}
const baseline = computed(() => normalized(props.config));
function applyConfig(source: any) { value.value = normalized(source); }
applyConfig(props.config);
watch(() => JSON.stringify(value.value) !== JSON.stringify(baseline.value), dirty => emit("dirty", dirty), {immediate:true,flush:"sync"});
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
  // U07：完整配置编辑已由 SchemaForm 承载（源码模式只回写合法 JSON），不再有裸 JSON
  // textarea 的解析失败路径；保存载荷仍为整份配置对象，与既有 API 逐字段一致。
  // U05：卡片墙只改交互形态——载荷结构与行编辑逐字段一致（tests/u05-config-contract.test.ts 锁定）。
  emit("save", value.value);
}
function clearPromptSha(reference: { sha256?: unknown }) {
  delete reference.sha256;
}
// ── U05 能力卡片墙 ────────────────────────────────────────────────────────────
// 卡片墙只重排交互形态（下拉行编辑→点选卡片），不改任何载荷字段：
// 模型/提示词/技能引用仍写 modelBinding.modelEntryId / promptRefs[] / skillRefs[]，
// 未在卡面呈现的既有键（temperature 等）原样保留——契约一致是硬判据（U05-02）。
const canEdit = computed(() => auth.can("edit"));
/** 模型卡：选中条目（id 比较走 String，兼容数字主键与演示字符串 id）。 */
const selectedModel = computed(() =>
  models.value.find(
    (m) => String(m?.id) === String(value.value.modelBinding?.modelEntryId),
  ),
);
/** 能力徽标：来自条目 capability 字段，文案经 dict（未知值兜底原值并告警）。 */
const modelCapabilities = computed(() =>
  (Array.isArray(selectedModel.value?.capabilities) ? selectedModel.value.capabilities : [])
    .filter((c: unknown) => typeof c === "string" && c !== "chat")
    .map((c: string) => ({ value: c, label: dictValue("model.capability", c) })),
);
const modelHealth = ref<{status?: string; checkedAt?: string; reason?: string}>();
const healthIssue = ref("");
const selfCheck = computed(() => readSelfCheck(auth, selectedModel.value?.id));
const modelManagementLink = computed(() => {
  if (auth.user?.pages && !auth.user.pages.includes("/model/management")) return "";
  return "#/model/management?provider=" + encodeURIComponent(String(selectedModel.value?.providerId ?? ""));
});
const canReadHealth = computed(() => auth.user?.pages ? auth.user.pages.includes("/system") : auth.roles.includes("ADMIN"));
const healthLabels: Record<string, string> = { HEALTHY: "健康", DEGRADED: "降级", UNHEALTHY: "不可用", UNKNOWN: "暂无有效检查" };
watch(() => [selectedModel.value?.id, canReadHealth.value, auth.generation] as const, async ([id, admin], _, onCleanup) => {
  let current = true;
  onCleanup(() => { current = false; });
  modelHealth.value = undefined;
  healthIssue.value = "";
  if (id == null || !admin) return;
  try {
    const result = await api<{status: string; checkedAt?: string; reason?:string}>(`/admin/model-health/${encodeURIComponent(id)}`);
    if (current) modelHealth.value = result;
  } catch {
    if (current) healthIssue.value = "检查记录暂时无法读取";
  }
}, {immediate:true});
function contextWindowLabel(entry: any): string {
  const n = Number(entry?.contextWindow);
  if (!Number.isFinite(n) || n <= 0) return "";
  return n >= 1024 ? `上下文 ${Math.round((n / 1024) * 10) / 10}K tokens` : `上下文 ${n} tokens`;
}
/** 提示词模板元信息（名称/变量列表）来自模板列表行；变量兼容字符串数组与对象数组。 */
function templateOf(code: unknown) {
  return templates.value.find((t) => t?.code === code);
}
function templateVariables(template: any): string[] {
  if (!Array.isArray(template?.variables)) return [];
  return template.variables
    .map((v: unknown) => (typeof v === "string" ? v : (v as any)?.name))
    .filter((v: unknown): v is string => typeof v === "string" && !!v);
}
/** 模板「预览」：跳 U10 的模板详情工作台（#/model/prompt-templates?focus=<code>）。 */
function templatePreviewHref(code: unknown) {
  return "#/model/prompt-templates?focus=" + encodeURIComponent(String(code ?? ""));
}
// 精确版本：按所选模板拉取已登记版本（同 SkillReferencePicker 的按需拉取模式）；
// 拉取失败或无版本时回退既有「版本数字输入」，能力不回归。
const promptVersions = ref<Record<string, number[]>>({});
const templateRows = ref<Record<string, any[]>>({});
const promptVersionIssue = ref("");
let promptVersionSeq = 0;
watch(
  () => (value.value.promptRefs || []).map((p: any) => p?.code).join("\u0000"),
  async (joined) => {
    const current = ++promptVersionSeq;
    for (const code of joined.split("\u0000")) {
      if (!code || promptVersions.value[code]) continue;
      try {
        const rows = await api<any[]>(`/admin/prompt-templates/${encodeURIComponent(code)}/versions`);
        if (current !== promptVersionSeq) return;
        templateRows.value = { ...templateRows.value, [code]: rows };
        promptVersions.value = {
          ...promptVersions.value,
          [code]: rows
            .map((r) => Number(r?.version ?? r?.versionNo))
            .filter((n) => Number.isInteger(n) && n > 0)
            .sort((a, b) => b - a),
        };
      } catch (e: any) {
        if (current !== promptVersionSeq) return;
        promptVersionIssue.value = e?.message ?? "模板版本拉取失败";
      }
    }
  },
  { immediate: true },
);
function exactTemplate(reference: { code: string; version?: number }) {
  return templateRows.value[reference.code]?.find(row => Number(row.versionNo ?? row.version) === Number(reference.version));
}
function versionEditable(code: unknown): boolean {
  return !(Array.isArray(promptVersions.value[String(code ?? "")]) && promptVersions.value[String(code ?? "")].length);
}
function versionOptions(code: unknown): number[] {
  return promptVersions.value[String(code ?? "")] ?? [];
}
/** 版本下拉选项文案：与模板当前版本一致的选项附状态文案（字典化，未知值兜底原值）。 */
function promptVersionLabel(code: unknown, version: number): string {
  const template = templateOf(code);
  return template && Number(template.currentVersion) === version
    ? `v${version} · ${dictValue("resource.status", template.status)}`
    : `v${version}`;
}
/** 技能卡墙：已发布技能网格（名称/职责摘要/最新发布版本徽标）。 */
const wallSearch = ref("");
const wallAllCategories = ref(false);
function latestPublishedVersion(skill: any): number | undefined {
  const published = publishedSkillVersions(skill)[0];
  if (published !== undefined) return published;
  const fallback = Number(skill?.currentVersion);
  return String(skill?.status) === "PUBLISHED" && Number.isInteger(fallback) && fallback > 0
    ? fallback
    : undefined;
}
const wallSkills = computed(() => {
  const keyword = wallSearch.value.trim().toLowerCase();
  return skills.value.filter(
    (skill) =>
      configurableSkill(skill, auth.roles)
      && (wallAllCategories.value || skillInCategory(skill, categoryCode(props.bizCategory, props.appCode)))
      && latestPublishedVersion(skill) !== undefined
      && (!keyword
        || [skill.name, skill.description, skill.code].some(
          (v) => typeof v === "string" && v.toLowerCase().includes(keyword),
        )),
  );
});
const boundCodes = computed(() => new Set((value.value.skillRefs || []).map((s: any) => s?.code)));
function boundSkillOf(code: unknown) {
  return skills.value.find((s) => s?.code === code);
}
/** 点选即绑定：与行编辑「选择技能」同语义（写 code，版本不显式固定→保存时由服务端按最新发布版固定）。 */
function bindSkill(skill: any) {
  if (!canEdit.value || boundCodes.value.has(skill?.code)) return;
  value.value.skillRefs.push({ code: skill.code, version: undefined });
}
// 已绑定技能的精确版本（同 SkillReferencePicker：按需拉取该技能的已发布版本）。
const skillVersionMap = ref<Record<string, number[]>>({});
const skillRows = ref<Record<string, any[]>>({});
const previewRole = ref("");
watch(() => [...auth.roles], roles => {
  if (!roles.includes(previewRole.value)) previewRole.value = roles.find(role => role !== "ADMIN") ?? roles[0] ?? "";
}, {immediate:true});
const roleRows = computed(() => (value.value.skillRefs || []).map((reference: any) => {
  const code = reference.code;
  const version = reference.version ?? skillVersionMap.value[code]?.[0];
  const skill = skillRows.value[code]?.find(row => Number(row.versionNo ?? row.version) === Number(version));
  return {code, name: boundSkillOf(code)?.name || code, version, impact:roleImpact(previewRole.value, auth.roles, value.value.guard || {}, reference, skill, String(value.value.toolProfile || "").trim())};
}));
const skillVersionIssue = ref("");
let skillVersionSeq = 0;
watch(
  () => (value.value.skillRefs || []).map((s: any) => s?.code).join("\u0000"),
  async (joined) => {
    const current = ++skillVersionSeq;
    for (const code of joined.split("\u0000")) {
      if (!code || skillVersionMap.value[code]) continue;
      try {
        const skill = await api(`/admin/skills/${encodeURIComponent(code)}`);
        if (current !== skillVersionSeq) return;
        skillRows.value = {...skillRows.value, [code]: Array.isArray(skill.versions) ? skill.versions : []};
        skillVersionMap.value = { ...skillVersionMap.value, [code]: publishedSkillVersions(skill) };
      } catch (e: any) {
        if (current !== skillVersionSeq) return;
        skillVersionIssue.value = e?.message ?? "技能版本拉取失败";
      }
    }
  },
  { immediate: true },
);
function boundVersionOptions(code: unknown): number[] {
  return skillVersionMap.value[String(code ?? "")] ?? [];
}
function boundVersionPlaceholder(code: unknown): string {
  const latest = boundVersionOptions(code)[0] ?? latestPublishedVersion(boundSkillOf(code));
  return latest !== undefined ? `默认最新发布版 v${latest}` : "默认最新发布版";
}
function setSkillVersion(reference: any, version: number | undefined) {
  Object.assign(reference, { version });
}
function skillContractHref(code: unknown) {
  return "#/skills/" + encodeURIComponent(String(code ?? ""));
}
defineExpose({ applyConfig, normalized, currentDraft: () => value.value });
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
    <!-- U05 能力卡片墙：模型卡 + 提示词卡（技能卡墙独占全宽一节）。分区骨架/保存行为不变。 -->
    <div class="card-wall">
      <section class="capability-card" aria-label="模型卡">
        <header class="card-head">
          <h3>推理模型</h3>
          <span v-if="selectedModel" class="muted">{{ selectedModel.provider?.name || selectedModel.provider?.code || selectedModel.providerCode || "" }}</span>
        </header>
        <el-select
          v-model="value.modelBinding.modelEntryId"
          clearable
          filterable
          placeholder="选择模型条目"
          aria-label="推理模型条目"
          ><el-option
            v-for="m in models"
            :key="m.id"
            :value="m.id"
            :label="m.displayName || m.modelName" /></el-select>
        <div v-if="selectedModel" class="capability-badges">
          <span class="badge">{{ contextWindowLabel(selectedModel) }}</span>
          <span v-for="cap in modelCapabilities" :key="cap.value" class="badge" :title="dict('model.capability.' + cap.value)">{{ cap.label }}</span>
        </div>
        <p v-else class="muted">选择模型条目后，这里显示它的上下文窗口与调用能力。</p>
        <div v-if="selectedModel" class="muted" aria-label="模型检查记录" role="status">
          <template v-if="canReadHealth">
            模型深度检查 · {{ healthIssue || (modelHealth ? healthLabels[modelHealth.status || ''] || "状态未知" : "读取中") }}
            <time v-if="modelHealth?.checkedAt" :datetime="modelHealth.checkedAt"> · 检查时间 {{ displayTime(modelHealth.checkedAt) }}</time>
            <span v-else-if="modelHealth"> · 当前缓存没有该条目的检查时间</span>
            <span v-if="modelHealth?.checkedAt && modelHealth.status !== 'HEALTHY' && checkReason(modelHealth)"> · {{ checkReason(modelHealth) }}</span>
            <a v-if="modelManagementLink" class="preview-link" :href="modelManagementLink">查看模型条目</a>
            <a v-else class="preview-link" href="#/system">查看模型检查</a>
            <p v-if="selfCheck && selfCheck.checkedAt !== modelHealth?.checkedAt" aria-label="本次登录的模型自检回执">
              最近手工自检 · {{ healthLabels[selfCheck.status] }}
              <time :datetime="selfCheck.checkedAt">{{ displayTime(selfCheck.checkedAt) }}</time>
              <span v-if="selfCheck.reason"> · {{ selfCheck.reason }}</span>
            </p>
          </template>
          <template v-else>当前账号未获模型深度检查记录的查看权限。</template>
        </div>
      </section>
      <section class="capability-card" aria-label="提示词卡">
        <header class="card-head">
          <h3>提示词</h3>
          <span v-if="value.promptSource === 'TEMPLATE'" class="badge">模板主来源</span>
        </header>
        <p v-if="value.promptSource === 'TEMPLATE'" class="muted">所选模板是提示词主来源。修改编码或版本后，保存时由服务端重新固定摘要；原运行快照保持不变。</p>
        <div v-for="(p, i) in value.promptRefs" :key="i" class="prompt-ref">
          <div class="row">
            <el-select v-model="p.code" filterable placeholder="选择模板" aria-label="提示词模板" @change="clearPromptSha(p)"
              ><el-option
                v-for="t in templates"
                :key="t.code"
                :value="t.code"
                :label="t.name || t.code" /></el-select
            ><el-input-number
              v-if="versionEditable(p.code)"
              v-model="p.version"
              :min="1"
              aria-label="模板版本"
              @change="clearPromptSha(p)"
            /><el-select
              v-else
              :model-value="p.version"
              aria-label="模板版本"
              placeholder="精确版本"
              @update:model-value="p.version = $event; clearPromptSha(p)"
              ><el-option
                v-for="v in versionOptions(p.code)"
                :key="v"
                :value="v"
                :label="promptVersionLabel(p.code, v)" /></el-select
            ><el-button v-if="value.promptSource !== 'TEMPLATE'" text @click="value.promptRefs.splice(i, 1)"
              >移除</el-button
            >
          </div>
          <p v-if="p.code" class="muted prompt-meta">
            草稿绑定版本 v{{ p.version ?? "—" }}
            <template v-if="templateVariables(exactTemplate(p)).length"
              >· 变量 <span class="font-mono">{{ templateVariables(exactTemplate(p)).join("、") }}</span></template
            ><a class="preview-link" :href="templatePreviewHref(p.code)">预览</a>
          </p>
          <TemplateEstimate v-if="p.code && p.version" :key="p.code + ':' + p.version" :code="p.code" :version="p.version"
            :row="exactTemplate(p)" />
        </div>
        <el-button v-if="value.promptSource !== 'TEMPLATE'" @click="value.promptRefs.push({ code: '', version: 1 })"
          >添加模板</el-button
        >
        <p v-if="promptVersionIssue" class="muted">模板版本列表拉取失败，可手工输入版本号：{{ promptVersionIssue }}</p>
        <el-form-item v-if="value.systemPrompt" label="内联提示词">
          <div style="width:100%">
            <el-input v-model="value.systemPrompt" type="textarea" :rows="7" aria-label="系统提示词" />
            <p class="muted">明确目标解析、工具顺序、本体规则、人工确认与结果表达；演示问法可在对话页直接选用。</p>
          </div>
        </el-form-item>
      </section>
    </div>
    <section class="capability-card skill-wall" aria-label="技能卡墙">
      <header class="card-head">
        <h3>可调用技能</h3>
        <div class="skill-toolbar">
          <el-input
            v-model="wallSearch"
            clearable
            placeholder="按名称或职责搜索"
            aria-label="搜索技能"
            class="skill-search"
          /><el-checkbox v-model="wallAllCategories">全部有权配置</el-checkbox>
        </div>
      </header>
      <div v-if="value.skillRefs.length" class="bound-zone">
        <h4>已绑定（{{ value.skillRefs.length }}）</h4>
        <div class="bound-grid">
          <div v-for="(s, i) in value.skillRefs" :key="i" class="bound-card" data-test="bound-skill-card">
            <div class="bound-head">
              <strong>{{ boundSkillOf(s.code)?.name || s.code || "（未选择技能）" }}</strong>
              <span v-if="s.code" class="font-mono muted">{{ s.code }}</span>
            </div>
            <p class="muted bound-desc">{{ boundSkillOf(s.code)?.description || "该技能不在当前目录中，仅可调整版本或移除。" }}</p>
            <div class="row bound-actions">
              <el-select
                v-if="boundVersionOptions(s.code).length"
                :model-value="s.version"
                :disabled="!canEdit"
                :placeholder="boundVersionPlaceholder(s.code)"
                aria-label="技能版本"
                class="version-select"
                @update:model-value="setSkillVersion(s, $event)"
                ><el-option
                  v-for="v in boundVersionOptions(s.code)"
                  :key="v"
                  :value="v"
                  :label="`v${v}`" /></el-select
              ><span v-else-if="s.code" class="muted">{{ boundVersionPlaceholder(s.code) }}</span>
              <a v-if="s.code" class="preview-link" :href="skillContractHref(s.code)">查看契约</a>
              <el-button v-if="canEdit" text type="danger" @click="value.skillRefs.splice(i, 1)">移除</el-button>
            </div>
          </div>
        </div>
      </div>
      <h4>可选技能（已发布）</h4>
      <div class="wall-grid">
        <component
          :is="canEdit ? 'button' : 'div'"
          v-for="skill in wallSkills"
          :key="skill.code"
          class="wall-card"
          :class="{ bound: boundCodes.has(skill.code) }"
          type="button"
          :aria-label="'绑定技能 ' + (skill.name || skill.code)"
          @click="bindSkill(skill)"
        >
          <span class="wall-name">{{ skill.name || skill.code }}</span>
          <span class="font-mono muted wall-code">{{ skill.code }}</span>
          <span class="wall-desc">{{ skill.description || "暂无职责摘要。" }}</span>
          <span class="wall-foot">
            <span v-if="latestPublishedVersion(skill) !== undefined" class="badge">最新发布 v{{ latestPublishedVersion(skill) }}</span>
            <span v-if="boundCodes.has(skill.code)" class="badge ok">已绑定</span>
          </span>
        </component>
      </div>
      <p v-if="!wallSkills.length" class="muted">没有匹配的已发布技能：调整搜索词，或勾选「全部有权配置」查看其他分类。</p>
      <p v-if="skillVersionIssue" class="muted">技能版本列表拉取失败：{{ skillVersionIssue }}</p>
    </section>
    <section class="capability-card" aria-label="策略与安全">
      <header class="card-head"><h3>策略与安全</h3></header>
      <el-form label-position="left" label-width="8rem"
        ><el-form-item label="关联本体"><OntologyPicker v-model="value.ontology" /></el-form-item
        ><el-form-item label="允许角色"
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
        ><RoleModeField v-model="value.guard.rolesMode" /><el-form-item label="数据分类要求"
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
      </div></el-form>
      <section aria-label="角色能力预览">
        <h4>角色能力预览</h4>
        <p class="muted">按当前草稿和所选技能版本试算单个角色。实际运行还会核验账号授权、数据范围和审批。</p>
        <el-select v-if="auth.roles.length" v-model="previewRole" aria-label="预览已授予角色">
          <el-option v-for="role in auth.roles" :key="role" :value="role" :label="dictValue('role', role)" />
        </el-select>
        <p v-else class="muted">当前身份没有可供试算的角色。</p>
        <ul v-if="previewRole && roleRows.length" aria-live="polite">
          <li v-for="row in roleRows" :key="row.code">{{ row.name }} · {{ row.version ? 'v' + row.version : '版本待定' }} · {{ row.impact }}</li>
        </ul>
        <p v-else-if="previewRole" class="muted">草稿尚未绑定技能。</p>
      </section>
    </section>
    <el-collapse
      ><el-collapse-item title="高级策略与完整配置"
        ><el-switch
          v-model="showAdvanced"
          active-text="使用完整配置编辑" />
        <!-- U07：完整配置编辑由 SchemaForm 按应用 config 契约生成（透传键不丢失），
             「源码」模式保留满足高级场景；不再提供裸 JSON textarea。 -->
        <SchemaForm
          v-if="showAdvanced"
          v-model="value"
          :schema="CHAT_CONFIG_SCHEMA"
          label="完整配置"
        /></el-collapse-item></el-collapse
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
/* U05 能力卡片墙：卡片布局只用 tokens 变量（红线：不新增裸色值）。 */
.card-wall {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(18rem, 1fr));
  gap: var(--sp-4, 1rem);
  margin: var(--sp-4, 1rem) 0;
}
.capability-card {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  padding: var(--sp-4, 1rem);
  display: grid;
  gap: var(--sp-3, 0.75rem);
  align-content: start;
  min-width: 0;
}
.skill-wall {
  margin-bottom: var(--sp-4, 1rem);
}
.card-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--sp-2, 0.5rem);
  flex-wrap: wrap;
}
.card-head h3,
.skill-wall h4 {
  margin: 0;
  font-size: var(--text-title, 1rem);
}
.capability-badges {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-2, 0.5rem);
}
.badge {
  padding: 0 var(--sp-2, 0.5rem);
  border-radius: 999px;
  font-size: var(--text-meta);
  color: var(--text-secondary);
  background: var(--surface-2);
  border: 1px solid var(--line);
}
.badge.ok {
  color: var(--st-ok-text);
  background: color-mix(in srgb, var(--st-ok) 15%, transparent);
  border-color: transparent;
}
.prompt-ref {
  display: grid;
  gap: var(--sp-1, 0.25rem);
}
.prompt-ref > .row {
  flex-wrap: wrap;
}
.prompt-meta {
  margin: 0;
  font-size: var(--text-meta);
  overflow-wrap: anywhere;
}
.preview-link {
  margin-left: var(--sp-2, 0.5rem);
  color: var(--brand-primary);
}
.skill-toolbar {
  display: flex;
  align-items: center;
  gap: var(--sp-3, 0.75rem);
  flex-wrap: wrap;
}
.skill-search {
  width: 14rem;
  max-width: 100%;
}
.bound-zone {
  border-top: 1px dashed var(--line);
  padding-top: var(--sp-3, 0.75rem);
  display: grid;
  gap: var(--sp-2, 0.5rem);
}
.bound-grid,
.wall-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(14rem, 1fr));
  gap: var(--sp-3, 0.75rem);
}
.bound-card {
  border: 1px solid color-mix(in srgb, var(--brand-primary) 40%, var(--line));
  border-radius: var(--radius);
  background: var(--surface-2);
  padding: var(--sp-3, 0.75rem);
  display: grid;
  gap: var(--sp-2, 0.5rem);
  min-width: 0;
}
.bound-head {
  display: grid;
  gap: 0 var(--sp-2, 0.5rem);
}
.bound-desc {
  margin: 0;
  font-size: var(--text-meta);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.bound-actions {
  align-items: center;
  flex-wrap: wrap;
  gap: var(--sp-2, 0.5rem);
}
.version-select {
  min-width: 10rem;
}
/* 可选技能卡：button 语义承载「点选即绑定」；只读视图渲染为 div（APPROVER）。 */
.wall-card {
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  padding: var(--sp-3, 0.75rem);
  display: grid;
  gap: var(--sp-1, 0.25rem);
  text-align: left;
  color: var(--ink);
  font: inherit;
  cursor: pointer;
  min-width: 0;
}
div.wall-card {
  cursor: default;
}
.wall-card.bound {
  border-color: color-mix(in srgb, var(--brand-primary) 55%, var(--line));
}
.wall-card:hover {
  border-color: var(--brand-primary);
}
.wall-name {
  font-weight: 650;
}
.wall-code {
  font-size: var(--text-meta);
  overflow-wrap: anywhere;
}
.wall-desc {
  font-size: var(--text-meta);
  color: var(--muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.wall-foot {
  display: flex;
  gap: var(--sp-2, 0.5rem);
  flex-wrap: wrap;
  margin-top: var(--sp-1, 0.25rem);
}
</style>
