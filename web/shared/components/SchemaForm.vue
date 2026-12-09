<script setup lang="ts">
import { computed, provide, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import Ajv2020 from "ajv/dist/2020";
import SchemaFields from "./SchemaFields.vue";
import SchemaNodeEditor from "./SchemaNodeEditor.vue";
import CodeEditor from "./CodeEditor.vue";
import {
  clone,
  formatAjvError,
  isRecord,
  locateParseError,
  locatePointer,
  normalizeNullableForAjv,
} from "../schema-form-json";
import { analyzeSchema } from "../schema-dialect";

/**
 * SchemaForm（U07）：JSON Schema → 表单。
 *
 * 两种模式：
 * - 数据模式（默认）：schema 描述被编辑值，SchemaFields 递归渲染；validate() 用 ajv
 *   （2020-12，方言先归一 nullable）整体校验，错误按字段路径就地显示。
 * - Schema 编辑模式（schemaEdit）：被编辑对象本身是 JSON Schema 文档，
 *   SchemaNodeEditor 表单化编辑；schema-dialect.ts 方言提示照旧显示（不阻塞）。
 *
 * 「源码」切换（两种模式共用）：CodeMirror 可编辑 + 实时校验 + 错误行定位；
 * 双向同步——表单改 → 源码刷新，源码合法 → 表单重建；非法 JSON 就地报错且不污染表单。
 * 提交载荷与既有 API 逐字段一致：本组件只改录入方式，不改字段语义。
 */
const props = withDefaults(
  defineProps<{
    /** 数据模式：被编辑值遵循的 JSON Schema（平台方言）。 */
    schema?: Record<string, unknown>;
    /** Schema 编辑模式：modelValue 本身是 JSON Schema 文档。 */
    schemaEdit?: boolean;
    modelValue: unknown;
    uploadArtifact?: (file: File) => Promise<string>;
    disabled?: boolean;
    /** 根节点展示名（折叠面板/标题）。 */
    label?: string;
    /** 数据模式根提示。 */
    rootHint?: string;
  }>(),
  { schemaEdit: false, disabled: false, label: "", rootHint: "" },
);

const emit = defineEmits<{ "update:modelValue": [value: unknown] }>();

const draft = ref<unknown>(clone(props.modelValue));
let lastEmitted = JSON.stringify(draft.value ?? null);

const errorsMap = ref<Record<string, string>>({});
provide("schema-form-errors", errorsMap);

// —— 外部值 → 草稿（跳过自己提交出去的内容，避免回显抖动） ——

watch(
  () => props.modelValue,
  (value) => {
    const text = JSON.stringify(value ?? null);
    if (text === lastEmitted) return;
    draft.value = clone(value);
    lastEmitted = text;
    if (validatedOnce) void validate();
  },
  { deep: true },
);

// —— ajv 校验器（数据模式；方言 nullable 归一后编译） ——

type ValidateFn = ((data: unknown) => boolean) & {
  errors?: Array<{ instancePath?: string; message?: string; params?: Record<string, unknown> }> | null;
};
let validator: ValidateFn | undefined;
watch(
  () => props.schema,
  () => {
    validator = undefined;
  },
  { immediate: true },
);
function ensureValidator(): ValidateFn | undefined {
  if (props.schemaEdit || !props.schema) return undefined;
  if (!validator) {
    const ajv = new Ajv2020({ allErrors: true, strict: false });
    validator = ajv.compile(normalizeNullableForAjv(props.schema) as object) as ValidateFn;
  }
  return validator;
}

// —— 提交（表单编辑 → 父级） ——

function commit() {
  const text = JSON.stringify(draft.value ?? null);
  if (text === lastEmitted) return;
  lastEmitted = text;
  emit("update:modelValue", clone(draft.value));
  if (validatedOnce) void validate();
}
watch(draft, () => commit(), { deep: true });

/** SchemaFields 根节点整体上交（虚拟模式/叶子根）。 */
function rootCommit(value: unknown) {
  draft.value = value;
  commit();
}

// —— 校验（字段级错误就地显示） ——

let validatedOnce = false;
const valid = ref(true);

async function validate(): Promise<boolean> {
  validatedOnce = true;
  const found: Record<string, string> = {};
  if (props.schemaEdit) {
    if (!isRecord(draft.value)) found["."] = "根节点必须是 JSON 对象，例如 {\"type\":\"object\"}";
  } else if (props.schema) {
    const check = ensureValidator();
    if (check && !check(draft.value)) {
      for (const error of check.errors ?? []) {
        const formatted = formatAjvError(error);
        if (formatted.path && !found[formatted.path]) found[formatted.path] = formatted.text;
        else if (!formatted.path && !found["."]) found["."] = formatted.text;
      }
    }
  }
  errorsMap.value = found;
  valid.value = Object.keys(found).length === 0;
  return valid.value;
}

// —— 源码模式（CodeMirror 可编辑 + ajv 校验 + 错误行定位） ——

const sourceOpen = ref(false);
const sourceText = ref("");
const sourceError = ref<{ text: string; line?: number } | null>(null);
const editorHost = ref<InstanceType<typeof CodeEditor> | null>(null);

/** Schema 编辑模式的方言提示（schema-dialect.ts）：不阻塞，只提示。 */
const dialectAnalysis = computed(() =>
  props.schemaEdit && sourceOpen.value ? analyzeSchema(sourceText.value) : undefined,
);

function pretty(value: unknown): string {
  return JSON.stringify(value ?? null, null, 2);
}

watch(sourceOpen, (open) => {
  if (open) {
    sourceText.value = pretty(draft.value);
    sourceError.value = null;
  }
});

function checkSource(text: string): { ok: true; value: unknown } | { ok: false; text: string; line?: number } {
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch (e: unknown) {
    const message = e instanceof Error ? e.message : String(e);
    const position = locateParseError(text, message);
    return { ok: false, text: `JSON 解析失败：${message}`, line: position?.line };
  }
  if (props.schemaEdit) {
    if (!isRecord(parsed)) return { ok: false, text: "根节点必须是 JSON 对象，例如 {\"type\":\"object\"}", line: 1 };
    return { ok: true, value: parsed };
  }
  const check = ensureValidator();
  if (check && !check(parsed)) {
    // 优先取带实例路径的错误（可定位到行）；仅有必填缺失时退化为首条。
    const errors = check.errors ?? [];
    const error = errors.find((item) => item.instancePath) || errors[0];
    const formatted = error ? formatAjvError(error) : { path: "", text: "不符合 Schema" };
    const position = locatePointer(text, error?.instancePath || "");
    return { ok: false, text: `${formatted.path ? `${formatted.path}: ` : ""}${formatted.text}`, line: position?.line };
  }
  return { ok: true, value: parsed };
}

function onSourceInput(text: string) {
  sourceText.value = text;
  const result = checkSource(text);
  if (!result.ok) {
    // 非法源码：错误就地显示、不回写表单（U07-03）。
    sourceError.value = { text: result.text, line: result.line };
    if (result.line) editorHost.value?.selectLine(result.line);
    return;
  }
  sourceError.value = null;
  draft.value = result.value;
  commit();
}

function copySource() {
  navigator.clipboard?.writeText(sourceText.value).then(
    () => ElMessage.success("已复制源码"),
    () => ElMessage.error("复制失败，请手动选择复制"),
  );
}

defineExpose({
  /** 字段级校验：错误就地显示，返回是否全部通过。 */
  validate,
  valid,
  errors: errorsMap,
  sourceOpen,
});

const rootLabel = computed(() => props.label || (props.schemaEdit ? "Schema" : "对象"));
</script>

<template>
  <div class="schema-form" :data-mode="schemaEdit ? 'schema' : 'data'">
    <div class="schema-form-head">
      <span class="schema-form-title">{{ rootLabel }}</span>
      <div class="schema-form-tools">
        <el-switch
          v-model="sourceOpen"
          active-text="源码"
          :disabled="disabled"
          aria-label="切换源码模式"
        />
        <el-button v-if="sourceOpen" text size="small" @click="copySource">复制</el-button>
      </div>
    </div>
    <p v-if="rootHint && !sourceOpen" class="muted">{{ rootHint }}</p>

    <template v-if="!sourceOpen">
      <!-- Schema 编辑模式 -->
      <SchemaNodeEditor v-if="schemaEdit && isRecord(draft)" :node="draft" :disabled="disabled" />
      <p v-else-if="schemaEdit" class="muted">当前值不是 JSON 对象，请切「源码」模式修正。</p>
      <!-- 数据模式 -->
      <SchemaFields
        v-else
        :schema="schema"
        :model-value="draft"
        :label="rootLabel"
        :level="0"
        :upload-artifact="uploadArtifact"
        :disabled="disabled"
        @commit="rootCommit"
      />
    </template>
    <template v-else>
      <CodeEditor ref="editorHost" :content="sourceText" @update:content="onSourceInput" />
      <div v-if="sourceError" class="source-error" role="alert" data-test="schema-form-source-error">
        <span class="source-error-main">{{ sourceError.text }}</span>
        <span v-if="sourceError.line" class="source-error-line">第 {{ sourceError.line }} 行</span>
      </div>
      <template v-if="dialectAnalysis && dialectAnalysis.ok">
        <el-alert
          v-for="(problem, index) in dialectAnalysis.problems.slice(0, 5)"
          :key="index"
          :title="problem.path ? `${problem.path}: ${problem.message}` : problem.message"
          type="warning"
          :closable="false"
          show-icon
          class="schema-dialect-alert"
        />
        <el-text v-if="dialectAnalysis.nullable.length" size="small" type="info"
          >已识别 {{ dialectAnalysis.nullable.length }} 个可空字段</el-text
        >
      </template>
    </template>
  </div>
</template>

<style scoped>
.schema-form {
  width: 100%;
}
.schema-form-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--sp-3, 0.75rem);
  margin-bottom: var(--sp-2, 0.5rem);
}
.schema-form-title {
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.schema-form-tools {
  display: flex;
  align-items: center;
  gap: var(--sp-2, 0.5rem);
}
.source-error {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-2, 0.5rem);
  border: 1px solid color-mix(in srgb, var(--st-fail, #f56c6c) 45%, transparent);
  background: color-mix(in srgb, var(--st-fail, #f56c6c) 10%, var(--surface, #fff));
  border-radius: var(--radius, 6px);
  padding: var(--sp-2, 0.5rem) var(--sp-3, 0.75rem);
  margin-top: var(--sp-2, 0.5rem);
}
.source-error-main {
  color: var(--st-fail-text, #c45656);
  overflow-wrap: anywhere;
}
.source-error-line {
  color: var(--muted, #909399);
  font-size: var(--text-meta, 12px);
}
.schema-dialect-alert {
  margin-top: var(--sp-2, 0.5rem);
}
</style>
