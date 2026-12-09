<script setup lang="ts">
// U13 助手样式主题化——集成控制台「体验编辑」面板内的「助手主题」分区。
// 线 A：九项参数表单（AssistantTheme 契约）+ 真 <agent-platform-assistant>
// （Shadow DOM）实时换肤预览 + 「复制 init 片段」（独立宿主 HTML 复制即用）。
// 线 B：「从风格图生成」上传 PNG/JPG ≤5MiB → canvas 缩放 ≤256 采样 →
// k-means（k=6，迭代 ≤10）按占比×饱和度加权提主色 → 派生草稿填入线 A 表单
// （纯白/纯黑底触发中位明度回退；算法只产草稿，人工确认定稿）。
// 覆盖关系（F10 定稿）：headerTitle/launcherLabel theme 优先，未传回退
// 体验编辑的标题（INT-03）；平台不落库，主题随嵌入片段交付（复制即用）。
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import {
  ASSISTANT_THEME_RADII,
  buildThemedEmbedHtml,
  contrastRatio,
  guardedTextOn,
  normalizeAssistantTheme,
  serializeAssistantTheme,
  type AssistantTheme,
  type NormalizedAssistantTheme,
} from "../../../../shared/assistant-theme";
import {
  extractThemeFromImageFile,
  textOnRatio,
  type ThemeExtraction,
} from "../../../../shared/assistant-theme-extract";
import { applyAssistantTheme, type AssistantThemeController } from "../../../../assistant.js/src/theme";
import { bubble, mountWidget } from "../../../../assistant.js/src/widget";
import type { Widget } from "../../../../assistant.js/src/types";
import { integrationClient } from "../../../../shared/api";
import { usePageOperation } from "../../usePageOperation";
import { parseExperiences } from "./integration-console";

const props = defineProps<{ appCode: string }>();
const { api } = usePageOperation();
const client = integrationClient(api);

/** 回退值展示（INT-03）：theme 未传文案字段时抽屉标题回退体验描述的标题。 */
const experienceTitle = ref("");
const experienceNote = ref("");
watch(
  () => props.appCode,
  async (code) => {
    experienceTitle.value = "";
    experienceNote.value = "";
    if (!code) return;
    try {
      const view = parseExperiences(await client.experience(code), code);
      const title = view.revisions.at(-1)?.title ?? "";
      experienceTitle.value = title;
      experienceNote.value = title ? `体验描述标题（回退值）：${title}` : "体验描述未配置标题";
    } catch {
      experienceNote.value = "体验描述未创建（回退值为空，用平台默认文案）";
    }
  },
  { immediate: true },
);

// —— 线 A 表单（空值=继承平台默认；九项与 AssistantTheme 契约一一对应） ——
const draft = reactive({
  brandColor: "",
  surface: "",
  textOn: "",
  radius: undefined as number | undefined,
  density: "" as "" | "cozy" | "compact",
  position: "" as "" | "br" | "bl",
  launcherLabel: "",
  headerTitle: "",
  mode: "" as "" | "dark" | "light" | "auto",
});
const DENSITY_OPTIONS = [
  { value: "cozy", label: "宽松 cozy（默认）" },
  { value: "compact", label: "紧凑 compact" },
] as const;
const POSITION_OPTIONS = [
  { value: "br", label: "右下 br（默认）" },
  { value: "bl", label: "左下 bl" },
] as const;
const MODE_OPTIONS = [
  { value: "", label: "平台默认（暗色）" },
  { value: "dark", label: "深色 dark" },
  { value: "light", label: "浅色 light" },
  { value: "auto", label: "跟随系统 auto" },
] as const;
// 预设色板含 #777777：U13-04 对比度护栏用例（低对比组合直接可选）。
const PRESET_COLORS = ["#0ea5e9", "#2563eb", "#16a34a", "#dc2626", "#777777", "#f59e0b"];

function draftToTheme(): NormalizedAssistantTheme {
  return normalizeAssistantTheme(cleanDraft());
}
function cleanDraft(): AssistantTheme {
  const out: AssistantTheme = {};
  if (draft.brandColor) out.brandColor = draft.brandColor;
  if (draft.surface) out.surface = draft.surface;
  if (draft.textOn) out.textOn = draft.textOn;
  if (draft.radius !== undefined) out.radius = draft.radius;
  if (draft.density) out.density = draft.density;
  if (draft.position) out.position = draft.position;
  if (draft.launcherLabel.trim()) out.launcherLabel = draft.launcherLabel.trim();
  if (draft.headerTitle.trim()) out.headerTitle = draft.headerTitle.trim();
  if (draft.mode) out.mode = draft.mode;
  return out;
}

const formError = ref("");
/** 对比度护栏的界面即时提示（SDK 注入侧另有 console 提示）。 */
const contrastHint = computed(() => {
  if (!draft.brandColor || !draft.textOn) return null;
  const guarded = guardedTextOn(draft.brandColor, draft.textOn);
  if (!guarded.fallback) return null;
  return {
    note: guarded.note ?? "",
    ratio: guarded.ratio,
  };
});
/** 显式 textOn 与主色的实际对比度（达标展示绿色，未达标展示回退提示）。 */
const explicitRatio = computed(() =>
  draft.brandColor && draft.textOn
    ? textOnRatio(draft.brandColor, draft.textOn)
    : null,
);

// —— 实时预览：真 assistant.js 组件（Shadow DOM），改参数即时换肤 ——
const stage = ref<HTMLElement | null>(null);
let widget: Widget | null = null;
let controller: AssistantThemeController | null = null;

// 预览取景样式：仅预览容器内把 fixed 布局转换为 absolute（不改变主题引擎
// 与组件自身的任何规则；嵌入宿主仍是 fixed 悬浮球+全屏抽屉）。
const PREVIEW_FRAME_CSS = [
  ".drawer{position:absolute!important;inset:0 auto 0 0!important;height:100%!important;width:min(100%,420px)!important;max-width:none!important;box-shadow:none!important}",
  ".ball{position:absolute!important;right:16px!important;bottom:16px!important}",
  ':host([data-position="bl"]) .ball{right:auto!important;left:16px!important}',
];

function seedSampleContent(w: Widget) {
  w.welcome.textContent = "您好，我是业务助手，可以帮您查询工单、统计与办理进度。";
  bubble(w, "帮我查一下昨天的工单量");
  bubble(w, "昨日共 128 单，其中待处理 12 单、已办结 116 单。需要看明细或导出报表吗？");
  w.drawer.style.display = "flex";
}

onMounted(() => {
  if (!stage.value) return;
  widget = mountWidget({ autoLauncher: true, mount: stage.value });
  const frame = document.createElement("style");
  frame.setAttribute("data-preview-frame", "");
  frame.textContent = PREVIEW_FRAME_CSS.join("");
  widget.root.append(frame);
  // 预览布线：无 runtime（不发请求），抽屉开关由预览容器代管。
  widget.close.addEventListener("click", hideDrawer);
  widget.ball?.addEventListener("click", showDrawer);
  seedSampleContent(widget);
  controller = applyAssistantTheme(widget, draftToTheme());
});
onBeforeUnmount(() => {
  controller?.dispose();
  widget?.host.remove();
  widget = null;
  controller = null;
});

function refreshPreview() {
  formError.value = "";
  let normalized: NormalizedAssistantTheme;
  try {
    normalized = draftToTheme();
  } catch (failure) {
    formError.value = failure instanceof Error ? failure.message : "主题参数不合法";
    return; // 保留上一次有效预览
  }
  controller?.update(normalized);
}

function showDrawer() {
  if (widget) widget.drawer.style.display = "flex";
}
function hideDrawer() {
  if (widget) widget.drawer.style.display = "none";
}

function resetDraft() {
  Object.assign(draft, {
    brandColor: "",
    surface: "",
    textOn: "",
    radius: undefined,
    density: "",
    position: "",
    launcherLabel: "",
    headerTitle: "",
    mode: "",
  });
  refreshPreview();
}

// —— 线 B：从风格图生成（前端 canvas 提色，不用 AI） ——
const extracting = ref(false);
const extraction = ref<ThemeExtraction | null>(null);
const extractError = ref("");

async function onStyleFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = ""; // 允许重复选择同一文件
  if (!file) return;
  extracting.value = true;
  extractError.value = "";
  try {
    const previewMode = (draft.mode === "light" ? "light" : "dark") as "light" | "dark";
    const result = await extractThemeFromImageFile(file, previewMode);
    extraction.value = result;
    // 算法只产草稿：填入线 A 表单，任一格仍可手改再预览。
    draft.brandColor = result.draft.brandColor ?? "";
    draft.surface = result.draft.surface ?? "";
    draft.textOn = result.draft.textOn ?? "";
    refreshPreview();
    if (result.fallback === "median-lightness") {
      ElMessage.warning("风格图以纯白/纯黑为主，已回退取中位明度簇；请手工确认主色");
    } else {
      ElMessage.success("已生成主题草稿：主色与表面色可继续手工调整");
    }
  } catch (failure) {
    extractError.value = failure instanceof Error ? failure.message : "提色失败";
  } finally {
    extracting.value = false;
  }
}

// —— 复制 init 片段（独立宿主 HTML，复制即用） ——
const snippet = ref("");
const destination = ref<"snippet" | "experience">("snippet");

function buildSnippet() {
  try {
    return buildThemedEmbedHtml({
      appCode: props.appCode || "<应用编码>",
      theme: normalizeAssistantTheme(cleanDraft()),
    });
  } catch (failure) {
    formError.value = failure instanceof Error ? failure.message : "主题参数不合法";
    return "";
  }
}

async function copySnippet() {
  const text = buildSnippet();
  if (!text) return;
  snippet.value = text;
  try {
    await navigator.clipboard.writeText(text);
    ElMessage.success("已复制 init 片段（独立宿主 HTML，复制即用）");
  } catch {
    ElMessage.info("已生成片段（见下方文本框），请手动复制");
  }
}

const snippetVisible = ref(false);
function showSnippet() {
  const text = buildSnippet();
  if (!text) return;
  snippet.value = text;
  snippetVisible.value = true;
}

/** 生效中的主题摘要（预览容器下方展示，便于核对九项）。 */
const effectiveSummary = computed(() => {
  try {
    const effective = draftToTheme();
    return serializeAssistantTheme(effective);
  } catch {
    return {};
  }
});
const ratioText = computed(() => {
  const theme = effectiveSummary;
  if (!theme.value.brandColor || !theme.value.textOn) return null;
  return contrastRatio(theme.value.textOn, theme.value.brandColor).toFixed(2);
});
</script>

<template>
  <section class="theme-panel" aria-label="助手主题">
    <h2>助手主题</h2>
    <p class="muted">
      主题参数随嵌入片段交付（复制即用，平台不落库）。覆盖关系：文案字段
      <strong>headerTitle / launcherLabel 以主题参数优先</strong>；theme 未传该字段时回退
      「体验编辑」的应用体验描述（INT-03 契约，{{ experienceNote || "读取中…" }}）；
      两者均未配置时用平台默认文案。颜色/圆角/密度/位置未设置时保持平台默认样式。
    </p>
    <div class="panel-grid">
      <div class="form-col">
        <el-form label-position="top" class="theme-form">
          <el-form-item label="主色 brandColor（按钮/悬浮球/焦点）">
            <div class="color-row">
              <el-color-picker v-model="draft.brandColor" :predefine="PRESET_COLORS" @change="refreshPreview" />
              <el-input v-model="draft.brandColor" placeholder="#0ea5e9（留空=平台默认）" maxlength="7" @input="refreshPreview" />
            </div>
          </el-form-item>
          <el-form-item label="表面色 surface（抽屉/输入区底色）">
            <div class="color-row">
              <el-color-picker v-model="draft.surface" :predefine="PRESET_COLORS" @change="refreshPreview" />
              <el-input v-model="draft.surface" placeholder="留空=按明暗域派生平台默认" maxlength="7" @input="refreshPreview" />
            </div>
          </el-form-item>
          <el-form-item label="主色上文字 textOn（自动对比度护栏）">
            <div class="color-row">
              <el-color-picker v-model="draft.textOn" :predefine="['#ffffff', '#000000', ...PRESET_COLORS]" @change="refreshPreview" />
              <el-input v-model="draft.textOn" placeholder="留空=按可读性自动派生黑白" maxlength="7" @input="refreshPreview" />
            </div>
            <p v-if="contrastHint" class="hint warn" role="status">
              对比度 {{ explicitRatio?.toFixed(2) }}:1 &lt; 4.5:1 —— {{ contrastHint.note }}
            </p>
            <p v-else-if="explicitRatio" class="hint ok">对比度 {{ explicitRatio.toFixed(2) }}:1（达标 ≥4.5）</p>
          </el-form-item>
          <div class="field-row">
            <el-form-item label="圆角 radius">
              <el-select v-model="draft.radius" clearable placeholder="默认（沿用现样式）" @change="refreshPreview">
                <el-option v-for="r in ASSISTANT_THEME_RADII" :key="r" :label="r + ' px'" :value="r" />
              </el-select>
            </el-form-item>
            <el-form-item label="密度 density">
              <el-select v-model="draft.density" placeholder="默认" @change="refreshPreview">
                <el-option v-for="o in DENSITY_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
              </el-select>
            </el-form-item>
          </div>
          <div class="field-row">
            <el-form-item label="悬浮球位置 position">
              <el-select v-model="draft.position" placeholder="默认" @change="refreshPreview">
                <el-option v-for="o in POSITION_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
              </el-select>
            </el-form-item>
            <el-form-item label="明暗 mode">
              <el-select v-model="draft.mode" placeholder="平台默认（暗色）" @change="refreshPreview">
                <el-option v-for="o in MODE_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
              </el-select>
            </el-form-item>
          </div>
          <el-form-item label="悬浮球文案 launcherLabel">
            <el-input v-model="draft.launcherLabel" maxlength="16" placeholder="留空=回退体验描述/平台默认（AI）" @input="refreshPreview" />
          </el-form-item>
          <el-form-item label="抽屉标题 headerTitle">
            <el-input v-model="draft.headerTitle" maxlength="64" placeholder="留空=回退体验描述标题/平台默认（智能助手）" @input="refreshPreview" />
          </el-form-item>
          <p v-if="formError" class="hint bad" role="alert">{{ formError }}</p>
          <div class="actions">
            <el-button @click="resetDraft">恢复平台默认</el-button>
          </div>
        </el-form>

        <section class="extract" aria-label="从风格图生成">
          <h3>从风格图生成（线 B · 本地 canvas 提色，不用 AI）</h3>
          <p class="muted">
            上传业务软件风格截图（PNG/JPG，≤5MiB）：缩放 ≤256px 采样 → k-means（k=6，迭代 ≤10）
            聚类 → 占比×饱和度加权选主色 → 派生表面色与文字色，产出草稿填入上方表单；
            纯白/纯黑底图触发中位明度回退。草稿可改任一格再预览，人工确认定稿。
          </p>
          <input
            type="file"
            accept="image/png,image/jpeg"
            aria-label="选择风格图"
            :disabled="extracting"
            @change="onStyleFile"
          />
          <p v-if="extracting" class="hint muted">正在提色…</p>
          <p v-if="extractError" class="hint bad" role="alert">{{ extractError }}</p>
          <div v-if="extraction" class="swatches">
            <span
              v-for="swatch in extraction.swatches"
              :key="swatch.hex"
              class="swatch"
              :class="{ active: swatch.hex.toLowerCase() === extraction!.brand.toLowerCase() }"
              :style="{ background: swatch.hex }"
              :title="swatch.hex + ' · 占比 ' + (swatch.share * 100).toFixed(1) + '%'"
            >{{ (swatch.share * 100).toFixed(0) }}%</span>
          </div>
          <p v-if="extraction" class="hint muted">
            提取主色 {{ extraction.brand }}
            <template v-if="extraction.fallback === 'median-lightness'">（纯白/纯黑底回退：中位明度簇）</template>
            ；已填入草稿，可继续手工修改。
          </p>
        </section>
      </div>

      <div class="preview-col">
        <h3>实时预览（真实 assistant.js 组件 · Shadow DOM）</h3>
        <div class="preview-toolbar">
          <el-button size="small" @click="showDrawer">显示抽屉</el-button>
          <el-button size="small" @click="hideDrawer">收起抽屉</el-button>
          <span class="muted">改任一参数即时换肤；抽屉标题/悬浮球按覆盖关系显示。</span>
        </div>
        <div ref="stage" class="preview-stage" aria-label="助手预览容器"></div>
        <div class="delivery">
          <h3>交付去向</h3>
          <el-radio-group v-model="destination">
            <el-radio value="snippet">复制即用（不落库）：主题只进嵌入片段</el-radio>
            <el-radio value="experience" disabled>并入体验描述（追加修订）</el-radio>
          </el-radio-group>
          <p class="muted">
            两种去向差异：复制即用=平台不存储，theme 随 init 片段进宿主页面；并入体验描述=主题参数随体验修订落库
            （需后端体验描述字段扩展，当前版本未开放，登记台账遗留）。当前以「复制即用」交付。
          </p>
          <div class="actions">
            <el-button type="primary" @click="copySnippet">复制 init 片段</el-button>
            <el-button @click="showSnippet">查看片段</el-button>
          </div>
          <pre v-if="snippetVisible" class="snippet">{{ snippet }}</pre>
          <p class="muted effective">
            生效参数：{{ JSON.stringify(effectiveSummary) }}
            <template v-if="ratioText"> · textOn 对比度 {{ ratioText }}:1</template>
          </p>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.theme-panel { border-top: 1px solid var(--line); margin-top: 16px; padding-top: 16px; }
.theme-panel h2 { font-size: var(--text-module, 1.125rem); margin: 0 0 8px; }
.theme-panel h3 { font-size: var(--text-title, 1rem); margin: 0 0 8px; }
.muted { color: var(--el-text-color-secondary, var(--muted)); font-size: var(--text-meta, 0.8125rem); }
.panel-grid { display: grid; grid-template-columns: minmax(320px, 1fr) minmax(360px, 1.2fr); gap: 16px; align-items: start; }
.color-row { display: flex; gap: 8px; align-items: center; width: 100%; }
.field-row { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.field-row .el-select { width: 100%; }
.hint { font-size: var(--text-meta, 0.8125rem); margin: 4px 0 0; }
.hint.warn { color: var(--st-suspend-text, #fcd34d); }
.hint.ok { color: var(--st-ok-text, #86efac); }
.hint.bad { color: var(--st-fail-text, #fca5a5); }
.actions { display: flex; gap: 8px; margin-top: 8px; }
.extract { border: 1px solid var(--line); border-radius: 8px; padding: 12px; margin-top: 16px; }
.swatches { display: flex; gap: 6px; flex-wrap: wrap; margin: 8px 0; }
.swatch {
  display: inline-flex; align-items: center; justify-content: center;
  width: 44px; height: 28px; border-radius: 6px; border: 1px solid var(--line);
  font-size: 11px; color: var(--ink); cursor: default;
}
.swatch.active { outline: 2px solid var(--brand-primary, #0ea5e9); outline-offset: 1px; }
.preview-toolbar { display: flex; gap: 8px; align-items: center; margin-bottom: 8px; flex-wrap: wrap; }
.preview-stage {
  position: relative; height: 420px; overflow: auto;
  background: var(--canvas, #090d16); border: 1px solid var(--line); border-radius: 8px;
}
.delivery { margin-top: 16px; }
.snippet { background: var(--surface-2, #162032); border: 1px solid var(--line); border-radius: 8px; padding: 10px; overflow: auto; max-height: 240px; font-size: var(--text-meta, 0.8125rem); white-space: pre-wrap; }
.effective { margin-top: 8px; overflow-wrap: anywhere; }
@media (max-width: 1100px) { .panel-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
