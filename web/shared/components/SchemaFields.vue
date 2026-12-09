<script setup lang="ts">
import { computed, inject, ref, type Ref } from "vue";
import SchemaFields from "./SchemaFields.vue";
import {
  describeRange,
  emptyValueFor,
  enumValues,
  isLongText,
  isRecord,
  normalizeType,
} from "../schema-form-json";

/**
 * SchemaForm 的递归字段渲染器（U07 数据模式）：
 * object=折叠面板（声明字段+透传键行，键不丢失）/ array=可增删行（item 递归）/
 * string=文本·长文 textarea·binary 文件控件 / number|integer=数字 / boolean=三态开关 /
 * enum=下拉。
 *
 * 数据流：容器节点的修改就地写入 props.modelValue（SchemaForm 持有的草稿对象）；
 * 叶子控件只发 commit(value) 由直接父级写入。modelValue 缺失的容器节点进入
 * "虚拟模式"（本地脚手架，提交时整体上交），避免为可选字段预建空壳破坏载荷等价性。
 * 折叠面板递归：第 1 层默认展开（卡面 §2）。
 *
 * 错误就地显示：SchemaForm provide 的 errorsMap（点号路径→中文文案）按本节点路径取用。
 */
const props = withDefaults(
  defineProps<{
    schema?: unknown;
    /** 本节点承载的值；容器节点缺失时进入虚拟模式。 */
    modelValue: unknown;
    /** el-form 的点号路径（根为 ""）。 */
    path?: string;
    label?: string;
    hint?: string;
    required?: boolean;
    /** 嵌套深度：object 折叠面板第 1 层默认展开。 */
    level?: number;
    uploadArtifact?: (file: File) => Promise<string>;
    disabled?: boolean;
    /** 动态键行里隐藏类型切换（递归深处保留完整编辑力）。 */
    allowTypeSwitch?: boolean;
  }>(),
  { path: "", label: "", hint: "", required: false, level: 0, disabled: false, allowTypeSwitch: true },
);

const emit = defineEmits<{ commit: [value: unknown] }>();

const errors = inject<Ref<Record<string, string>> | null>("schema-form-errors", null);
const errorText = computed(() => (errors?.value[props.path] ?? "") || "");
const uploading = ref<Record<string, boolean>>({});
const fileIssue = ref("");

const typeInfo = computed(() => normalizeType(props.schema));
const isEnum = computed(
  () => typeInfo.value.type !== "object" && typeInfo.value.type !== "array" && enumValues(props.schema) !== undefined,
);
const enumOptions = computed(() => (enumValues(props.schema) || []).map((value) => ({ value, label: String(value) })));
const isBinary = computed(() => typeInfo.value.type === "string" && isRecord(props.schema) && props.schema.format === "binary");
const longText = computed(() => isLongText(props.schema, props.modelValue));
const maxLength = computed(() => (isRecord(props.schema) && typeof props.schema.maxLength === "number" ? props.schema.maxLength : undefined));
const numberMin = computed(() => (isRecord(props.schema) && typeof props.schema.minimum === "number" ? props.schema.minimum : undefined));
const numberMax = computed(() => (isRecord(props.schema) && typeof props.schema.maximum === "number" ? props.schema.maximum : undefined));

// —— 容器（对象/数组）结构 ——

const isObjectNode = computed(() => typeInfo.value.type === "object" && !isEnum.value);
const isArrayNode = computed(() => typeInfo.value.type === "array" && !isEnum.value);
/** 虚拟模式：容器值缺失，编辑落在本地脚手架上，整体 commit。 */
const isVirtual = computed(() => (isObjectNode.value || isArrayNode.value) && !(isObjectNode.value ? isRecord(props.modelValue) : Array.isArray(props.modelValue)));

const fallback = ref<Record<string, unknown> | unknown[]>(isObjectNode.value ? {} : []);

/** 就地可写的目标（真实容器或虚拟脚手架）。 */
const writable = computed<Record<string, unknown> | unknown[]>(() =>
  isVirtual.value ? fallback.value : (props.modelValue as Record<string, unknown>),
);

const declared = computed(() => {
  if (!isRecord(props.schema)) return [];
  const properties = props.schema.properties;
  if (!isRecord(properties)) return [];
  const required: unknown[] = Array.isArray(props.schema.required) ? (props.schema.required as unknown[]) : [];
  return Object.entries(properties).map(([name, childSchema]) => ({
    name,
    schema: childSchema,
    required: required.includes(name),
    label: fieldLabel(childSchema, name),
    hint: fieldHint(childSchema),
  }));
});

function fieldLabel(childSchema: unknown, name: string): string {
  if (isRecord(childSchema)) {
    const title = typeof childSchema.title === "string" ? childSchema.title : "";
    if (title) return title;
    const description = typeof childSchema.description === "string" ? childSchema.description : "";
    if (description) return description.split(/[。；;\n]/)[0] || name;
  }
  return name;
}

function fieldHint(childSchema: unknown): string {
  if (!isRecord(childSchema)) return "";
  const description = typeof childSchema.description === "string" ? childSchema.description : "";
  const range = describeRange(childSchema);
  return [description, range ? `取值范围 ${range}` : ""].filter(Boolean).join(" ");
}

const allowExtraKeys = computed(() => {
  if (!isRecord(props.schema)) return true;
  return props.schema.additionalProperties !== false;
});

/** 未声明的既有键（透传字段）渲染为动态键行，保证保存时不丢数据。 */
const extraKeys = computed(() => {
  if (!allowExtraKeys.value || !isRecord(writable.value)) return [];
  const declaredNames = new Set(declared.value.map((field) => field.name));
  return Object.keys(writable.value).filter((key) => !declaredNames.has(key));
});

const arrayRows = computed(() => (Array.isArray(writable.value) ? (writable.value as unknown[]) : []));
const itemSchemas = computed<unknown[]>(() => {
  if (!isRecord(props.schema)) return [];
  const items = props.schema.items;
  if (Array.isArray(items)) return items;
  if (isRecord(items)) return [items];
  return [];
});
const isTuple = computed(() => Array.isArray(isRecord(props.schema) ? props.schema.items : undefined));

/** 折叠面板：根节点（level 0）不套面板直接平铺；第 1 层默认展开。 */
const collapseKey = computed(() => props.label || props.path || "node");
const collapseOpen = ref<string[]>([]);
if ((props.level || 0) > 0 && (props.level || 0) <= 1) collapseOpen.value = [collapseKey.value];
const useCollapse = computed(() => (props.level || 0) > 0 && (declared.value.length > 0 || extraKeys.value.length > 0));

/** 声明字段是否需要 el-form-item 包裹：带 properties 的嵌套对象自带折叠面板标题，不重复包一层。 */
function needsFormItem(childSchema: unknown): boolean {
  const kind = normalizeType(childSchema).type;
  if (kind !== "object") return true;
  return !isRecord(childSchema) || !isRecord(childSchema.properties) || Object.keys(childSchema.properties).length === 0;
}

// —— 写入 ——

/** 子节点上交：就地写入真实容器，或虚拟模式下整体上交。 */
function assign(key: string, value: unknown) {
  if (isVirtual.value) {
    if (isRecord(fallback.value)) {
      if (value === undefined || value === "") delete fallback.value[key];
      else fallback.value[key] = value;
      emit("commit", JSON.parse(JSON.stringify(fallback.value)));
    }
    return;
  }
  const target = props.modelValue;
  if (!isRecord(target)) return;
  if (value === undefined || value === "") {
    if (key in target) delete target[key];
  } else target[key] = value;
}

function replaceRow(index: number, value: unknown) {
  if (isVirtual.value) {
    if (Array.isArray(fallback.value)) {
      fallback.value[index] = value;
      emit("commit", JSON.parse(JSON.stringify(fallback.value)));
    }
    return;
  }
  if (!Array.isArray(props.modelValue)) return;
  props.modelValue[index] = value;
}

function addKey() {
  const target = writable.value;
  if (!isRecord(target)) return;
  let index = 1;
  while (`field${index}` in target) index++;
  assign(`field${index}`, "");
}

function addRow() {
  if (isVirtual.value) {
    if (Array.isArray(fallback.value)) {
      const items = isRecord(props.schema) ? props.schema.items : undefined;
      fallback.value.push(items && !Array.isArray(items) ? emptyValueFor(items) : undefined);
      emit("commit", JSON.parse(JSON.stringify(fallback.value)));
    }
    return;
  }
  if (!Array.isArray(props.modelValue)) return;
  const items = isRecord(props.schema) ? props.schema.items : undefined;
  if (Array.isArray(items)) {
    if (props.modelValue.length < items.length) props.modelValue.push(emptyValueFor(items[props.modelValue.length]));
    return;
  }
  props.modelValue.push(emptyValueFor(items));
}

function removeRow(index: number) {
  if (isVirtual.value) {
    if (Array.isArray(fallback.value)) {
      fallback.value.splice(index, 1);
      emit("commit", JSON.parse(JSON.stringify(fallback.value)));
    }
    return;
  }
  if (!Array.isArray(props.modelValue)) return;
  props.modelValue.splice(index, 1);
}

function removeKey(key: string) {
  if (isVirtual.value) {
    if (isRecord(fallback.value)) {
      delete fallback.value[key];
      emit("commit", JSON.parse(JSON.stringify(fallback.value)));
    }
    return;
  }
  if (!isRecord(props.modelValue)) return;
  delete props.modelValue[key];
}

function renameKey(oldKey: string, next: string) {
  const trimmed = next.trim();
  const target = writable.value;
  if (!isRecord(target)) return;
  if (!trimmed || trimmed === oldKey || trimmed in target) return;
  const entries = Object.entries(target);
  const rebuilt: Record<string, unknown> = {};
  for (const [key, value] of entries) rebuilt[key === oldKey ? trimmed : key] = value;
  if (isVirtual.value) {
    fallback.value = rebuilt;
    emit("commit", JSON.parse(JSON.stringify(rebuilt)));
    return;
  }
  // 就地重建键序（props.modelValue 引用保持不变）。
  const source = props.modelValue as Record<string, unknown>;
  for (const key of Object.keys(source)) delete source[key];
  Object.assign(source, rebuilt);
}

// —— 动态键行类型编辑（显式类型切换替代裸 JSON 文本框） ——

const ROW_KINDS: Array<{ value: string; label: string }> = [
  { value: "string", label: "文本" },
  { value: "number", label: "数值" },
  { value: "boolean", label: "开关" },
  { value: "stringList", label: "字符串列表" },
  { value: "object", label: "对象" },
  { value: "array", label: "数组" },
  { value: "null", label: "空值" },
];

function rowKind(value: unknown): string {
  if (value === null) return "null";
  if (Array.isArray(value)) return value.every((item) => typeof item === "string") ? "stringList" : "array";
  if (typeof value === "number") return "number";
  if (typeof value === "boolean") return "boolean";
  if (isRecord(value)) return "object";
  return "string";
}

function rowKindSchema(value: unknown): unknown {
  if (value === null) return { type: "null" };
  if (Array.isArray(value)) {
    const first = value.find((item) => item !== undefined);
    return { type: "array", items: first !== undefined ? rowKindSchema(first) : { type: "string" } };
  }
  if (typeof value === "number") return { type: "number" };
  if (typeof value === "boolean") return { type: "boolean" };
  if (isRecord(value)) return { type: "object" };
  return { type: "string" };
}

function setRowKind(key: string, kind: string) {
  const scaffold =
    kind === "stringList"
      ? []
      : kind === "object"
        ? {}
        : kind === "array"
          ? []
          : kind === "boolean"
            ? false
            : kind === "null"
              ? null
              : kind === "number"
                ? ""
                : "";
  assign(key, scaffold);
}

// —— binary 文件控件（沿用 artifactId 回填逻辑） ——

async function pickFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  const fieldKey = props.path || props.label;
  if (!props.uploadArtifact) {
    fileIssue.value = "当前页面未提供文件上传入口，请粘贴已有产物标识（artifactId）";
    input.value = "";
    return;
  }
  if (file.size > 64 * 1024 * 1024) {
    fileIssue.value = "文件超过 64MB 上限";
    input.value = "";
    return;
  }
  uploading.value = { ...uploading.value, [fieldKey]: true };
  fileIssue.value = "";
  try {
    emit("commit", await props.uploadArtifact(file));
  } catch (e: unknown) {
    fileIssue.value = e instanceof Error ? e.message : "文件上传失败";
  } finally {
    uploading.value = { ...uploading.value, [fieldKey]: false };
    input.value = "";
  }
}

// —— 叶子 commit 的空值语义（clearable 下拉清空=删除字段） ——

function leafCommit(value: unknown) {
  emit("commit", value === "" ? undefined : value);
}
</script>

<template>
  <!-- 叶子节点：枚举/文件/布尔/数字/文本 -->
  <template v-if="!isObjectNode && !isArrayNode">
    <el-select
      v-if="isEnum"
      :model-value="modelValue"
      clearable
      filterable
      :aria-label="path || label"
      :disabled="disabled"
      @update:model-value="leafCommit"
    >
      <el-option v-for="option in enumOptions" :key="String(option.value)" :value="option.value" :label="option.label" />
    </el-select>
    <div v-else-if="isBinary" class="artifact-input">
      <input type="file" :aria-label="path || label" :disabled="disabled || !uploadArtifact || uploading[path || label]" @change="pickFile" />
      <el-input
        :model-value="typeof modelValue === 'string' ? modelValue : ''"
        :aria-label="`${path || label}（artifactId）`"
        :disabled="disabled"
        placeholder="上传后自动填入 artifactId，也可粘贴已有 ID"
        @update:model-value="leafCommit"
      />
      <span v-if="uploading[path || label]" class="muted">上传中…</span>
      <span v-if="fileIssue" class="field-error" role="alert">{{ fileIssue }}</span>
    </div>
    <el-select
      v-else-if="typeInfo.type === 'boolean'"
      :model-value="modelValue"
      clearable
      :aria-label="path || label"
      :disabled="disabled"
      @update:model-value="leafCommit"
    >
      <el-option label="是" :value="true" />
      <el-option label="否" :value="false" />
    </el-select>
    <el-input-number
      v-else-if="typeInfo.type === 'number' || typeInfo.type === 'integer'"
      :model-value="typeof modelValue === 'number' ? modelValue : undefined"
      :precision="typeInfo.type === 'integer' ? 0 : undefined"
      :min="numberMin"
      :max="numberMax"
      :aria-label="path || label"
      :disabled="disabled"
      @update:model-value="leafCommit"
    />
    <span v-else-if="typeInfo.type === 'null'" class="muted">固定空值 null</span>
    <el-input
      v-else-if="typeInfo.type === 'string' && longText"
      :model-value="typeof modelValue === 'string' ? modelValue : ''"
      type="textarea"
      :rows="4"
      :maxlength="maxLength"
      :aria-label="path || label"
      :disabled="disabled"
      @update:model-value="leafCommit"
    />
    <el-input
      v-else
      :model-value="typeof modelValue === 'string' ? modelValue : ''"
      :maxlength="maxLength"
      :aria-label="path || label"
      :disabled="disabled"
      @update:model-value="leafCommit"
    />
    <span v-if="errorText" class="field-error" role="alert">{{ errorText }}</span>
    <span v-if="hint && !errorText" class="field-hint">{{ hint }}</span>
  </template>

  <!-- 数组节点：可增删行，item 递归 -->
  <div v-else-if="isArrayNode" class="array-node">
    <div v-if="!arrayRows.length" class="muted array-empty">暂无条目</div>
    <div v-for="(row, index) in arrayRows" :key="index" class="array-row" :data-row="index">
      <div class="array-row-head">
        <span class="array-row-index">第 {{ index + 1 }} 项</span>
        <el-button text type="danger" :disabled="disabled" @click="removeRow(index)">移除</el-button>
      </div>
      <SchemaFields
        :schema="isTuple ? itemSchemas[index] : itemSchemas[0]"
        :model-value="row"
        :path="`${path}.${index}`"
        :label="`第 ${index + 1} 项`"
        :level="(level || 0) + 1"
        :upload-artifact="uploadArtifact"
        :disabled="disabled"
        :allow-type-switch="false"
        @commit="(value: unknown) => replaceRow(index, value)"
      />
    </div>
    <el-button
      v-if="!isTuple || arrayRows.length < itemSchemas.length"
      text
      type="primary"
      :disabled="disabled"
      class="array-add"
      @click="addRow"
      >添加条目</el-button
    >
    <span v-if="errorText" class="field-error" role="alert">{{ errorText }}</span>
  </div>

  <!-- 对象节点：折叠面板递归（根节点平铺），声明字段 + 透传键行 -->
  <div v-else class="object-node">
    <el-collapse v-if="useCollapse" v-model="collapseOpen" class="object-collapse">
      <el-collapse-item :name="collapseKey" :title="collapseKey">
        <div class="object-fields">
          <template v-for="field in declared" :key="field.name">
            <el-form-item v-if="needsFormItem(field.schema)" :label="field.label" :required="field.required" :prop="path ? `${path}.${field.name}` : field.name">
              <SchemaFields
                :schema="field.schema"
                :model-value="isRecord(writable) ? writable[field.name] : undefined"
                :path="path ? `${path}.${field.name}` : field.name"
                :label="field.name"
                :hint="field.hint"
                :required="field.required"
                :level="(level || 0) + 1"
                :upload-artifact="uploadArtifact"
                :disabled="disabled"
                @commit="(value: unknown) => assign(field.name, value)"
              />
            </el-form-item>
            <SchemaFields
              v-else
              :schema="field.schema"
              :model-value="isRecord(writable) ? writable[field.name] : undefined"
              :path="path ? `${path}.${field.name}` : field.name"
              :label="field.label"
              :hint="field.hint"
              :required="field.required"
              :level="(level || 0) + 1"
              :upload-artifact="uploadArtifact"
              :disabled="disabled"
              @commit="(value: unknown) => assign(field.name, value)"
            />
          </template>
          <div v-for="key in extraKeys" :key="key" class="record-row" :data-record-key="key">
            <div class="record-head">
              <el-input
                :model-value="key"
                class="record-key"
                :aria-label="`字段名 ${key}`"
                :disabled="disabled"
                @change="(value: string) => renameKey(key, value)"
              />
              <el-select
                v-if="allowTypeSwitch"
                :model-value="rowKind(isRecord(writable) ? writable[key] : undefined)"
                class="record-kind"
                :aria-label="`${key} 值类型`"
                :disabled="disabled"
                @update:model-value="(kind: string) => setRowKind(key, kind)"
              >
                <el-option v-for="kind in ROW_KINDS" :key="kind.value" :value="kind.value" :label="kind.label" />
              </el-select>
              <el-button text type="danger" :disabled="disabled" @click="removeKey(key)">移除</el-button>
            </div>
            <SchemaFields
              :schema="rowKindSchema(isRecord(writable) ? writable[key] : undefined)"
              :model-value="isRecord(writable) ? writable[key] : undefined"
              :path="path ? `${path}.${key}` : key"
              :label="key"
              :level="(level || 0) + 1"
              :upload-artifact="uploadArtifact"
              :disabled="disabled"
              :allow-type-switch="false"
              @commit="(value: unknown) => assign(key, value)"
            />
          </div>
          <el-button v-if="allowExtraKeys" text type="primary" :disabled="disabled" class="record-add" @click="addKey"
            >添加字段</el-button
          >
        </div>
      </el-collapse-item>
    </el-collapse>
    <template v-else>
      <div class="object-fields">
        <template v-for="field in declared" :key="field.name">
          <el-form-item v-if="needsFormItem(field.schema)" :label="field.label" :required="field.required" :prop="path ? `${path}.${field.name}` : field.name">
            <SchemaFields
              :schema="field.schema"
              :model-value="isRecord(writable) ? writable[field.name] : undefined"
              :path="path ? `${path}.${field.name}` : field.name"
              :label="field.name"
              :hint="field.hint"
              :required="field.required"
              :level="(level || 0) + 1"
              :upload-artifact="uploadArtifact"
              :disabled="disabled"
              @commit="(value: unknown) => assign(field.name, value)"
            />
          </el-form-item>
          <SchemaFields
            v-else
            :schema="field.schema"
            :model-value="isRecord(writable) ? writable[field.name] : undefined"
            :path="path ? `${path}.${field.name}` : field.name"
            :label="field.label"
            :hint="field.hint"
            :required="field.required"
            :level="(level || 0) + 1"
            :upload-artifact="uploadArtifact"
            :disabled="disabled"
            @commit="(value: unknown) => assign(field.name, value)"
          />
        </template>
        <div v-for="key in extraKeys" :key="key" class="record-row" :data-record-key="key">
          <div class="record-head">
            <el-input
              :model-value="key"
              class="record-key"
              :aria-label="`字段名 ${key}`"
              :disabled="disabled"
              @change="(value: string) => renameKey(key, value)"
            />
            <el-select
              v-if="allowTypeSwitch"
              :model-value="rowKind(isRecord(writable) ? writable[key] : undefined)"
              class="record-kind"
              :aria-label="`${key} 值类型`"
              :disabled="disabled"
              @update:model-value="(kind: string) => setRowKind(key, kind)"
            >
              <el-option v-for="kind in ROW_KINDS" :key="kind.value" :value="kind.value" :label="kind.label" />
            </el-select>
            <el-button text type="danger" :disabled="disabled" @click="removeKey(key)">移除</el-button>
          </div>
          <SchemaFields
            :schema="rowKindSchema(isRecord(writable) ? writable[key] : undefined)"
            :model-value="isRecord(writable) ? writable[key] : undefined"
            :path="path ? `${path}.${key}` : key"
            :label="key"
            :level="(level || 0) + 1"
            :upload-artifact="uploadArtifact"
            :disabled="disabled"
            :allow-type-switch="false"
            @commit="(value: unknown) => assign(key, value)"
          />
        </div>
        <el-button v-if="allowExtraKeys" text type="primary" :disabled="disabled" class="record-add" @click="addKey"
          >添加字段</el-button
        >
      </div>
    </template>
    <span v-if="errorText" class="field-error" role="alert">{{ errorText }}</span>
  </div>
</template>

<style scoped>
.object-collapse {
  border: none;
  width: 100%;
}
.object-collapse :deep(.el-collapse-item__header) {
  color: var(--el-text-color-regular);
  font-weight: 600;
}
.object-fields {
  width: 100%;
}
.array-node,
.record-row {
  width: 100%;
}
.array-row {
  border: 1px solid var(--line, #dcdfe6);
  border-radius: var(--radius, 6px);
  padding: var(--sp-2, 0.5rem);
  margin-bottom: var(--sp-2, 0.5rem);
}
.array-row-head,
.record-head {
  display: flex;
  align-items: center;
  gap: var(--sp-2, 0.5rem);
  margin-bottom: var(--sp-1, 0.25rem);
}
.record-key {
  max-width: 16rem;
}
.record-kind {
  width: 8rem;
}
.field-error {
  display: block;
  width: 100%;
  color: var(--el-color-danger);
  font-size: var(--text-meta, 12px);
  line-height: 1.5;
}
.field-hint {
  display: block;
  width: 100%;
  color: var(--muted, #909399);
  font-size: var(--text-meta, 12px);
  line-height: 1.5;
}
.array-empty {
  padding: var(--sp-1, 0.25rem) 0;
}
.artifact-input {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-2, 0.5rem);
  align-items: center;
  width: 100%;
}
</style>
