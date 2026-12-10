<script setup lang="ts">
import RoleModeField from "./RoleModeField.vue";
import { computed, ref, watch } from "vue";
import Wizard, { type WizardStepDef } from "../../shared/components/Wizard.vue";
import SchemaForm from "../../shared/components/SchemaForm.vue";
import CodeViewer from "../../shared/CodeViewer.vue";
import ErrorMessage from "../../shared/components/ErrorMessage.vue";
import SkillBusinessFields from "./SkillBusinessFields.vue";
import OpenApiImport from "./OpenApiImport.vue";

/**
 * 技能注册向导（U07 重构）：Wizard 外壳（el-steps + localStorage 草稿）+ SchemaForm
 * 表单化五处裸 JSON——输入/输出 Schema、process 子契约、守卫属性全部走 SchemaForm
 * （Schema 本身的编辑用「Schema 编辑模式」，均保留源码切换）；末步检查注册改为分组
 * 只读摘要（CodeViewer），不再是裸 pre。
 *
 * 契约纪律：提交载荷与既有 API 逐字段一致（value 形状不变），只改录入方式；
 * SkillBusinessFields 子组件与 submit 失败回跳对应步的口径保留。
 */
const props = defineProps<{ initial: any }>();
const emit = defineEmits<{ save: [value: any]; "open-imported": [code: string] }>();

const mode = ref("manual");
const step = ref(0);
const value = ref(JSON.parse(JSON.stringify(props.initial)));
// 守卫与 process 结构兜底：SchemaForm 需要 record 根（未填时为空对象，载荷语义不变）。
if (!value.value.guard || typeof value.value.guard !== "object") value.value.guard = { roles: [], attributes: {} };
if (!value.value.guard.attributes || typeof value.value.guard.attributes !== "object") value.value.guard.attributes = {};
// R10/SCN-004：PROCESS登记走process子契约（ProcessContract.parse），不提交endpoint/httpMapping；
// 切换类型清除不相容隐藏字段，避免隐藏值随表单进入其他类型的草稿。
watch(
  () => value.value.type,
  (type) => {
    if (type === "PROCESS") {
      for (const field of ["endpoint", "httpMapping", "toolName", "authRef"]) delete value.value[field];
      if (value.value.process === undefined || value.value.process === null || typeof value.value.process !== "object")
        value.value.process = {};
    } else {
      delete value.value.process;
      if (type !== "MCP") delete value.value.toolName;
    }
  },
);

const roles = ref<string>((value.value.guard?.roles || []).join(", "));

function selectedRoles() {
  return roles.value.split(",").map((role) => role.trim()).filter(Boolean);
}

// 角色文本也同步至向导保存的模型，避免恢复草稿时只保留匹配方式、丢失角色。
watch(roles, () => {
  value.value.guard.roles = selectedRoles();
});

const wizardSteps: WizardStepDef[] = [
  { key: "basic", title: "基本信息" },
  { key: "connection", title: "接口连接" },
  { key: "schemas", title: "输入输出" },
  { key: "execution", title: "执行属性" },
  { key: "guard", title: "权限守卫" },
  { key: "review", title: "检查注册" },
];

const wizardRef = ref<InstanceType<typeof Wizard> | null>(null);
const processForm = ref<InstanceType<typeof SchemaForm> | null>(null);
const inputForm = ref<InstanceType<typeof SchemaForm> | null>(null);
const outputForm = ref<InstanceType<typeof SchemaForm> | null>(null);
const guardForm = ref<InstanceType<typeof SchemaForm> | null>(null);

// —— 字段级校验（el-form rules 就地显示；提交前用同一组函数逐段复检） ——

const CODE_PATTERN = /^[a-z][a-z0-9_]{1,63}$/;
const ENDPOINT_PATTERN = /^https?:\/\//;
const codeRules = [
  { required: true, message: "请填写技能编码", trigger: "blur" },
  {
    validator: (_rule: unknown, v: string, callback: (error?: Error) => void) =>
      CODE_PATTERN.test(v || "") ? callback() : callback(new Error("编码需小写字母开头，2–64 位小写字母/数字/下划线")),
    trigger: "blur",
  },
];
const nameRules = [{ required: true, message: "请填写技能名称", trigger: "blur" }];
const endpointRules = [
  { required: true, message: "请填写调用端点", trigger: "blur" },
  {
    validator: (_rule: unknown, v: string, callback: (error?: Error) => void) =>
      ENDPOINT_PATTERN.test(v || "") ? callback() : callback(new Error("请填写 http/https 服务地址")),
    trigger: "blur",
  },
];
const toolNameRules = [{ required: true, message: "请填写远端准确工具名（区分大小写）", trigger: "blur" }];

function validateCode(): string {
  if (!value.value.code || !CODE_PATTERN.test(value.value.code)) return "请填写合法编码（小写字母开头，2–64 位）";
  return "";
}
function validateName(): string {
  return value.value.name ? "" : "请填写技能名称";
}

// SchemaForm 的 validate：错误就地显示；组件未挂载（如渲染桩环境）视为通过。
async function checkForm(form: { validate: () => Promise<boolean> } | null | undefined, label: string): Promise<string> {
  const ok = await form?.validate();
  return ok === false ? `${label}未通过校验，请按字段提示修正` : "";
}

async function validateStage(stage: number): Promise<string> {
  if (stage === 0) return validateCode() || validateName();
  if (stage === 1) {
    if (value.value.type === "PROCESS") return await checkForm(processForm.value, "process 子契约");
    if (!ENDPOINT_PATTERN.test(value.value.endpoint || "")) return "请填写 http/https 服务地址";
    if (value.value.type === "MCP" && !(value.value.toolName || "").trim()) return "请填写远端准确工具名（区分大小写）";
    return "";
  }
  if (stage === 2) {
    return (await checkForm(inputForm.value, "输入 Schema")) || (await checkForm(outputForm.value, "输出 Schema"));
  }
  if (stage === 4) return await checkForm(guardForm.value, "属性限制");
  return "";
}

const error = ref("");

async function next() {
  error.value = "";
  const text = await validateStage(step.value);
  if (text) {
    error.value = text;
    return;
  }
  step.value++;
}

function prev() {
  step.value--;
}

async function submit() {
  error.value = "";
  for (const stage of [0, 1, 2, 4]) {
    const text = await validateStage(stage);
    if (text) {
      step.value = stage;
      error.value = text;
      return;
    }
  }
  // guard 载荷与既有 API 逐字段一致：roles 逗号分隔输入解析为数组。
  value.value.guard = {
    ...(value.value.guard.rolesMode !== undefined ? { rolesMode: value.value.guard.rolesMode } : {}),
    roles: selectedRoles(),
    attributes: value.value.guard?.attributes ?? {},
  };
  wizardRef.value?.clearDraft();
  emit("save", value.value);
}

function applyDraft(payload: { value: unknown; step: number }) {
  value.value = payload.value as any;
  if (!value.value.guard || typeof value.value.guard !== "object") value.value.guard = { roles: [], attributes: {} };
  roles.value = (value.value.guard?.roles || []).join(", ");
  step.value = payload.step;
}

// —— 末步检查注册：分组只读摘要（CodeViewer），不再是裸 pre ——

const reviewGroups = computed(() => {
  const groups: Array<{ title: string; data: unknown }> = [
    {
      title: "基本信息",
      data: {
        code: value.value.code,
        name: value.value.name,
        type: value.value.type,
        description: value.value.description,
        bizCategories: value.value.bizCategories,
        businessSystemCode: value.value.businessSystemCode,
        accessPolicy: value.value.accessPolicy,
      },
    },
    { title: "输入 JSON Schema", data: value.value.inputSchema },
    { title: "输出 JSON Schema", data: value.value.outputSchema },
    { title: "执行属性", data: value.value.execution },
    { title: "权限守卫", data: { roles: roles.value, rolesMode: value.value.guard?.rolesMode ?? "all", attributes: value.value.guard?.attributes ?? {} } },
  ];
  if (value.value.type === "PROCESS") {
    groups.splice(1, 0, { title: "process 子契约", data: value.value.process ?? {} });
  } else {
    groups.splice(
      1,
      0,
      {
        title: "接口连接",
        data: {
          endpoint: value.value.endpoint,
          authRef: value.value.authRef,
          ...(value.value.type === "MCP" ? { toolName: value.value.toolName } : {}),
          timeoutMs: value.value.timeoutMs,
        },
      },
    );
  }
  return groups;
});
</script>
<template>
  <el-radio-group v-model="mode" aria-label="注册方式" style="margin-bottom: 1rem">
    <el-radio-button value="manual">手工注册</el-radio-button>
    <el-radio-button value="openapi">OpenAPI 导入</el-radio-button>
  </el-radio-group>
  <OpenApiImport v-if="mode === 'openapi'" @open-imported="emit('open-imported', $event)" />
  <Wizard
    v-else
    ref="wizardRef"
    v-model:step="step"
    :steps="wizardSteps"
    :model-value="value"
    draft-key="skill-register"
    :draft-rev="1"
    finish-text="确认注册"
    @next="next"
    @prev="prev"
    @finish="submit"
    @restore="applyDraft"
  >
    <!-- 基本信息 -->
    <template v-if="step === 0">
      <SkillBusinessFields :value="value" />
      <el-form-item label="技能编码" required prop="code" :rules="codeRules">
        <el-input v-model="value.code" aria-label="技能编码" />
      </el-form-item>
      <el-form-item label="技能名称" required prop="name" :rules="nameRules">
        <el-input v-model="value.name" aria-label="技能名称" />
      </el-form-item>
      <el-form-item label="技能类型">
        <el-radio-group v-model="value.type">
          <el-radio-button v-for="t in ['HTTP', 'MCP', 'ALGORITHM', 'PROCESS']" :key="t" :value="t">{{ t }}</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="说明（帮助模型理解何时使用）">
        <el-input v-model="value.description" type="textarea" />
      </el-form-item>
    </template>
    <!-- 接口连接 -->
    <template v-else-if="step === 1 && value.type === 'PROCESS'">
      <SchemaForm
        ref="processForm"
        v-model="value.process"
        schema-edit
        label="process 子契约"
        root-hint="command 为参数数组且首元素是绝对路径（不做 shell 拼接）；endpoint/httpMapping 与 PROCESS 互斥。登记通过不代表 worker 可执行，运行出口由正式配置与预算准入决定。"
      />
    </template>
    <template v-else-if="step === 1">
      <el-form-item :label="value.type === 'MCP' ? 'MCP SSE 地址' : '调用端点'" required prop="endpoint" :rules="endpointRules">
        <el-input v-model="value.endpoint" placeholder="https://..." />
      </el-form-item>
      <p v-if="value.type === 'MCP'" class="muted">填写远端 SSE 地址；当前版本使用 SSE 连接。</p>
      <el-form-item v-if="value.type === 'MCP'" label="准确工具名（区分大小写）" required prop="toolName" :rules="toolNameRules">
        <el-input v-model="value.toolName" placeholder="与远端 tools/list 的 name 完全一致" />
        <span class="muted">保存草稿后可检查远端工具。检查仅列取工具，不执行调用或替换合同。</span>
      </el-form-item>
      <el-form-item label="凭据引用">
        <el-input v-model="value.authRef" placeholder="secret_ref，不填写凭据明文" />
      </el-form-item>
      <el-form-item label="超时毫秒">
        <el-input-number v-model="value.timeoutMs" :min="100" :max="300000" />
      </el-form-item>
    </template>
    <!-- 输入输出：Schema 编辑模式（表单 + 源码切换） -->
    <template v-else-if="step === 2">
      <SchemaForm ref="inputForm" v-model="value.inputSchema" schema-edit label="输入 JSON Schema" />
      <SchemaForm ref="outputForm" v-model="value.outputSchema" schema-edit label="输出 JSON Schema" />
    </template>
    <!-- 执行属性 -->
    <template v-else-if="step === 3">
      <el-form-item
        v-for="[k, label] in [
          ['readonly', '只读操作'],
          ['sideEffect', '存在写入或外部副作用'],
          ['idempotent', '支持幂等'],
          ['cancellable', '支持取消'],
        ]"
        :key="k"
        :label="label"
      >
        <el-switch v-model="value.execution[k]" />
      </el-form-item>
      <el-alert
        v-if="!value.execution.readonly"
        title="写操作必须声明副作用与幂等语义；运行时仍执行权限检查与确认。"
        :closable="false"
        type="warning"
      />
    </template>
    <!-- 权限守卫：属性限制表单化（动态键行 + 源码切换） -->
    <template v-else-if="step === 4">
      <el-form-item label="允许角色（逗号分隔）">
        <el-input v-model="roles" />
      </el-form-item>
      <RoleModeField v-model="value.guard.rolesMode" />
      <SchemaForm ref="guardForm" v-model="value.guard.attributes" :schema="{ type: 'object' }" label="属性限制" />
    </template>
    <!-- 检查注册：分组只读摘要 -->
    <template v-else-if="step === 5">
      <el-alert title="注册产生待验收版本。发布仍由服务端验收与门禁决定。" :closable="false" />
      <section v-for="group in reviewGroups" :key="group.title" class="review-group">
        <h3>{{ group.title }}</h3>
        <CodeViewer :content="JSON.stringify(group.data ?? {}, null, 2)" />
      </section>
    </template>
    <ErrorMessage :error="error" />
  </Wizard>
</template>
<style scoped>
.review-group {
  margin-top: var(--sp-3, 0.75rem);
}
.review-group h3 {
  margin: 0 0 var(--sp-2, 0.5rem);
  font-size: 1rem;
}
</style>
