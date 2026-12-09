<script setup lang="ts">
import { computed, ref } from "vue";
import SchemaNodeEditor from "./SchemaNodeEditor.vue";
import { isRecord } from "../schema-form-json";

/**
 * SchemaForm 的「Schema 编辑模式」递归编辑器（U07）：
 * 被编辑对象本身是 JSON Schema 文档（平台方言）。管理关键字（type/nullable/title/
 * description/enum/format/长度与范围/properties/required/items/additionalProperties）
 * 全部表单化；其余关键字（$ref/$defs/allOf 等）原样透传，仅提示走源码模式。
 *
 * 根节点 type 锁定为 object（平台契约：技能输入/输出、process 子契约、守卫属性都是
 * 对象形状）。所有修改就地写入 props.node（SchemaForm 持有的草稿对象）。
 */
const props = withDefaults(
  defineProps<{
    node: Record<string, unknown>;
    path?: string;
    /** 根节点：type 锁定 object。 */
    root?: boolean;
    level?: number;
    disabled?: boolean;
  }>(),
  { path: "", root: false, level: 0, disabled: false },
);

const TYPE_OPTIONS = [
  { value: "object", label: "对象" },
  { value: "string", label: "文本" },
  { value: "number", label: "数值" },
  { value: "integer", label: "整数" },
  { value: "boolean", label: "布尔" },
  { value: "array", label: "数组" },
];

const nodeType = computed(() => (typeof props.node.type === "string" ? props.node.type : "object"));
const isNullable = computed(() => props.node.nullable === true);
const hasRef = computed(() => props.node.$ref !== undefined);

const enumItems = computed(() => (Array.isArray(props.node.enum) ? (props.node.enum as unknown[]) : []));
const propertyNames = computed(() => (isRecord(props.node.properties) ? Object.keys(props.node.properties) : []));
const requiredNames = computed(() => (Array.isArray(props.node.required) ? (props.node.required as string[]) : []));

const collapseKey = computed(() => props.path || "schema");
const collapseOpen = ref<string[]>([]);
if ((props.level || 0) <= 1) collapseOpen.value = [collapseKey.value];

function setType(type: string) {
  props.node.type = type;
  if (type === "array" && !isRecord(props.node.items)) props.node.items = { type: "string" };
  if (type === "object" && !isRecord(props.node.properties)) props.node.properties = {};
}

function setNullable(value: boolean | string | number | undefined) {
  const on = value === true;
  if (on) props.node.nullable = true;
  else delete props.node.nullable;
}

function setManaged(key: string, value: unknown) {
  if (value === undefined || value === "" || (Array.isArray(value) && value.length === 0)) {
    if (key in props.node) delete props.node[key];
  } else props.node[key] = value;
}

// —— enum 行编辑 ——

function addEnumItem() {
  const list = Array.isArray(props.node.enum) ? (props.node.enum as unknown[]) : [];
  list.push("");
  props.node.enum = list;
}
function removeEnumItem(index: number) {
  if (!Array.isArray(props.node.enum)) return;
  (props.node.enum as unknown[]).splice(index, 1);
  if ((props.node.enum as unknown[]).length === 0) delete props.node.enum;
}
function setEnumItem(index: number, value: string) {
  if (!Array.isArray(props.node.enum)) return;
  (props.node.enum as unknown[])[index] = value;
}

// —— properties 行编辑（改名同步 required） ——

function addProperty() {
  if (!isRecord(props.node.properties)) props.node.properties = {};
  const properties = props.node.properties as Record<string, unknown>;
  let index = 1;
  while (`field${index}` in properties) index++;
  properties[`field${index}`] = { type: "string" };
}
function removeProperty(name: string) {
  if (!isRecord(props.node.properties)) return;
  delete (props.node.properties as Record<string, unknown>)[name];
  if (Object.keys(props.node.properties as Record<string, unknown>).length === 0) delete props.node.properties;
  if (Array.isArray(props.node.required)) {
    const rest = (props.node.required as string[]).filter((item) => item !== name);
    if (rest.length) props.node.required = rest;
    else delete props.node.required;
  }
}
function renameProperty(oldKey: string, next: string) {
  const trimmed = next.trim();
  if (!isRecord(props.node.properties) || !trimmed || trimmed === oldKey || trimmed in (props.node.properties as Record<string, unknown>)) return;
  const properties = props.node.properties as Record<string, unknown>;
  const rebuilt: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(properties)) rebuilt[key === oldKey ? trimmed : key] = value;
  props.node.properties = rebuilt;
  if (Array.isArray(props.node.required)) {
    props.node.required = (props.node.required as string[]).map((item) => (item === oldKey ? trimmed : item));
  }
}
function setRequired(names: string[]) {
  if (names.length) props.node.required = names;
  else delete props.node.required;
}

const forbidAdditional = computed(() => props.node.additionalProperties === false);
function setForbidAdditional(value: boolean | string | number | undefined) {
  if (value === true) props.node.additionalProperties = false;
  else delete props.node.additionalProperties;
}

// —— 数组 items ——

function itemType(): Record<string, unknown> {
  if (!isRecord(props.node.items)) props.node.items = { type: "string" };
  return props.node.items as Record<string, unknown>;
}
</script>

<template>
  <div class="schema-node" :class="{ 'schema-root': root }">
    <p v-if="root" class="muted schema-root-hint">根节点固定为对象 Schema（type: object）；引用、模式组合等高级写法请切「源码」。</p>
    <el-form-item v-if="!root" label="类型" :prop="path ? `${path}.type` : 'type'">
      <el-select :model-value="nodeType" :disabled="disabled" aria-label="Schema 类型" @update:model-value="setType">
        <el-option v-for="option in TYPE_OPTIONS" :key="option.value" :value="option.value" :label="option.label" />
      </el-select>
    </el-form-item>
    <el-form-item v-if="!root" label="可空（nullable）" :prop="path ? `${path}.nullable` : 'nullable'">
      <el-switch :model-value="isNullable" :disabled="disabled" aria-label="可空" @update:model-value="setNullable" />
    </el-form-item>
    <el-form-item label="标题（title）" :prop="path ? `${path}.title` : 'title'">
      <el-input :model-value="typeof node.title === 'string' ? node.title : ''" :disabled="disabled" aria-label="标题" @update:model-value="(v: string) => setManaged('title', v)" />
    </el-form-item>
    <el-form-item label="说明（description）" :prop="path ? `${path}.description` : 'description'">
      <el-input
        :model-value="typeof node.description === 'string' ? node.description : ''"
        type="textarea"
        :rows="2"
        :disabled="disabled"
        aria-label="说明"
        @update:model-value="(v: string) => setManaged('description', v)"
      />
    </el-form-item>

    <el-form-item v-if="nodeType === 'string'" label="枚举（enum，留空表示不限定）" :prop="path ? `${path}.enum` : 'enum'">
      <div class="enum-rows">
        <div v-for="(item, index) in enumItems" :key="index" class="enum-row">
          <el-input :model-value="String(item)" :aria-label="`枚举值 ${index + 1}`" :disabled="disabled" @change="(v: string) => setEnumItem(index, v)" />
          <el-button text type="danger" :disabled="disabled" @click="removeEnumItem(index)">移除</el-button>
        </div>
        <el-button text type="primary" :disabled="disabled" @click="addEnumItem">添加枚举值</el-button>
      </div>
    </el-form-item>
    <el-form-item v-if="nodeType === 'string'" label="格式（format，如 uuid / binary）" :prop="path ? `${path}.format` : 'format'">
      <el-input :model-value="typeof node.format === 'string' ? node.format : ''" :disabled="disabled" aria-label="格式" @update:model-value="(v: string) => setManaged('format', v)" />
    </el-form-item>
    <div v-if="nodeType === 'string'" class="pair-row">
      <el-form-item label="最小长度" :prop="path ? `${path}.minLength` : 'minLength'">
        <el-input-number :model-value="typeof node.minLength === 'number' ? node.minLength : undefined" :min="0" :disabled="disabled" aria-label="最小长度" @update:model-value="(v: number | undefined) => setManaged('minLength', v)" />
      </el-form-item>
      <el-form-item label="最大长度" :prop="path ? `${path}.maxLength` : 'maxLength'">
        <el-input-number :model-value="typeof node.maxLength === 'number' ? node.maxLength : undefined" :min="0" :disabled="disabled" aria-label="最大长度" @update:model-value="(v: number | undefined) => setManaged('maxLength', v)" />
      </el-form-item>
    </div>
    <div v-if="nodeType === 'number' || nodeType === 'integer'" class="pair-row">
      <el-form-item label="最小值" :prop="path ? `${path}.minimum` : 'minimum'">
        <el-input-number :model-value="typeof node.minimum === 'number' ? node.minimum : undefined" :disabled="disabled" aria-label="最小值" @update:model-value="(v: number | undefined) => setManaged('minimum', v)" />
      </el-form-item>
      <el-form-item label="最大值" :prop="path ? `${path}.maximum` : 'maximum'">
        <el-input-number :model-value="typeof node.maximum === 'number' ? node.maximum : undefined" :disabled="disabled" aria-label="最大值" @update:model-value="(v: number | undefined) => setManaged('maximum', v)" />
      </el-form-item>
    </div>

    <!-- 数组：items 递归 -->
    <el-collapse v-if="nodeType === 'array'" v-model="collapseOpen" class="node-collapse">
      <el-collapse-item name="items" title="条目 Schema（items）">
        <SchemaNodeEditor :node="itemType()" :path="path ? `${path}.items` : 'items'" :level="(level || 0) + 1" :disabled="disabled" />
      </el-collapse-item>
    </el-collapse>

    <!-- 对象：属性表 + 必填 -->
    <template v-if="nodeType === 'object'">
      <div v-if="hasRef" class="muted">存在 $ref 引用：请在「源码」模式查看编辑。</div>
      <el-form-item label="必填字段（required）" :prop="path ? `${path}.required` : 'required'">
        <el-select
          :model-value="requiredNames"
          multiple
          filterable
          allow-create
          default-first-option
          placeholder="从已声明属性中选择，回车可补充"
          :disabled="disabled || propertyNames.length === 0"
          aria-label="必填字段"
          @update:model-value="setRequired"
        >
          <el-option v-for="name in propertyNames" :key="name" :value="name" :label="name" />
        </el-select>
      </el-form-item>
      <el-form-item label="禁止未声明的附加属性（additionalProperties: false）">
        <el-switch :model-value="forbidAdditional" :disabled="disabled" aria-label="禁止附加属性" @update:model-value="setForbidAdditional" />
      </el-form-item>
      <div v-for="name in propertyNames" :key="name" class="property-row" :data-property="name">
        <div class="property-head">
          <el-input :model-value="name" class="property-name" :aria-label="`属性名 ${name}`" :disabled="disabled" @change="(v: string) => renameProperty(name, v)" />
          <el-button text type="danger" :disabled="disabled" @click="removeProperty(name)">移除</el-button>
        </div>
        <el-collapse v-model="collapseOpen" class="node-collapse">
          <el-collapse-item :name="`${collapseKey}.${name}`" :title="name">
            <SchemaNodeEditor
              :node="(node.properties as Record<string, unknown>)[name] as Record<string, unknown>"
              :path="path ? `${path}.properties.${name}` : `properties.${name}`"
              :level="(level || 0) + 1"
              :disabled="disabled"
            />
          </el-collapse-item>
        </el-collapse>
      </div>
      <el-button text type="primary" :disabled="disabled" class="property-add" @click="addProperty">添加属性</el-button>
    </template>
  </div>
</template>

<style scoped>
.schema-node {
  width: 100%;
}
.schema-root-hint {
  margin-top: 0;
}
.node-collapse,
.property-row {
  width: 100%;
  margin-bottom: var(--sp-2, 0.5rem);
}
.property-head {
  display: flex;
  align-items: center;
  gap: var(--sp-2, 0.5rem);
}
.property-name {
  max-width: 18rem;
}
.enum-rows,
.enum-row {
  width: 100%;
}
.enum-row {
  display: flex;
  align-items: center;
  gap: var(--sp-2, 0.5rem);
  margin-bottom: var(--sp-1, 0.25rem);
}
.pair-row {
  display: flex;
  gap: var(--sp-4, 1rem);
}
</style>
