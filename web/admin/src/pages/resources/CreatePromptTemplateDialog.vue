<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from "vue";
import { useApi } from "../../../../shared/api";
import ErrorMessage from "../../../../shared/components/ErrorMessage.vue";
import { ElMessage } from "element-plus";
import {
  promptVariableTypes,
  withPromptVariables,
  type PromptTemplateForm,
} from "./prompt-template-form";

const props = defineProps<{ modelValue: boolean; form: PromptTemplateForm; busy: boolean }>();
const emit = defineEmits<{
  (e: "update:modelValue", value: boolean): void;
  (e: "save"): void;
}>();
const api = useApi();
const description = ref("");
const publicDescription = ref(false);
const generating = ref(false);
const generationError = ref("");
let request: AbortController | undefined;

function clearGeneration() {
  request?.abort();
  request = undefined;
  generating.value = false;
  generationError.value = "";
  description.value = "";
  publicDescription.value = false;
}
watch(() => props.modelValue, clearGeneration, { flush: "sync" });
onBeforeUnmount(clearGeneration);
watch(description, () => (publicDescription.value = false));

async function generateStarter() {
  if (generating.value || !publicDescription.value || !description.value.trim() || props.form.content.trim()) return;
  const active = new AbortController();
  request = active;
  const form = props.form;
  generating.value = true;
  generationError.value = "";
  try {
    const draft = await api<{ name: string; content: string }>(
      "/admin/prompt-template-drafts/generate",
      "POST",
      { description: description.value.trim(), dataClassification: "public" },
      active.signal,
    );
    if (request !== active || !props.modelValue || form !== props.form || form.content.trim()) return;
    if (typeof draft?.name !== "string" || typeof draft?.content !== "string" || !draft.content.trim()) {
      throw new Error("模型未返回可用初稿");
    }
    form.content = draft.content;
    if (!form.name.trim()) form.name = draft.name;
  } catch (error) {
    if (request === active && !active.signal.aborted) {
      generationError.value = error instanceof Error ? error.message : "生成初稿失败，请稍后重试";
    }
  } finally {
    if (request === active) {
      request = undefined;
      generating.value = false;
    }
  }
}

function identifyVariables() {
  const variables = withPromptVariables(props.form.content, props.form.variables);
  const added = variables.length - props.form.variables.length;
  props.form.variables = variables;
  if (added) ElMessage.success("已添加 " + added + " 个正文变量");
  else ElMessage.info("没有需要添加的正文变量");
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="创建提示词模板"
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-form label-position="top" @submit.prevent="!generating && emit('save')">
      <el-form-item label="模板编码" required>
        <el-input v-model="form.code" maxlength="64" placeholder="例如 document_qa" />
        <p class="field-hint">应用用它引用模板。请填写租户内唯一的英文编码。</p>
      </el-form-item>
      <el-form-item label="模板名称" required>
        <el-input v-model="form.name" placeholder="例如 资料问答助手" />
      </el-form-item>
      <el-form-item label="模板内容" required>
        <div class="prompt-generation">
          <el-input v-model="description" :disabled="generating" type="textarea" :rows="3" maxlength="3000" show-word-limit
            aria-label="软件或业务说明"
            placeholder="例如，接入设备报修软件，用户要登记故障和查询进度。先收集设备编号、地点和现象，越权时引导联系管理员。" />
          <p class="field-hint">描述业务对象、日常任务、已有能力、权限限制或期望输出。点击生成会把这段说明发送给已配置的模型。</p>
          <div class="starter-actions">
            <el-checkbox v-model="publicDescription" :disabled="generating">确认这段说明可对外发送</el-checkbox>
            <el-button :loading="generating"
              :disabled="busy || !publicDescription || !description.trim() || Boolean(form.content.trim())"
              @click="generateStarter">按说明生成初稿</el-button>
          </div>
          <ErrorMessage :error="generationError" />
        </div>
        <el-input v-model="form.content" type="textarea" aria-label="模板内容" :rows="8"
          placeholder="告诉模型要做什么、依据什么、怎样输出，以及信息不足时怎么处理。" />
        <p class="field-hint">
          初稿可直接编辑。要生成另一份，先清空正文；也可以保存草稿后，在下方详情面板的「编辑正文」分区继续用「AI
          生成初稿」迭代。保存后在详情面板登记变量、试渲染并发布版本，发布后供智能体引用。
        </p>
      </el-form-item>
      <el-form-item label="模板变量">
        <div class="variable-list">
          <p class="field-hint">
            普通对话模板可留空。正文需要额外的运行输入时，用
            <code v-pre>{{topic}}</code> 这样的占位符。变量名称须和运行输入键一致；详情面板的变量面板会在保存前拦截未登记的正文变量。
          </p>
          <div v-for="(variable, index) in form.variables" :key="index" class="variable-row">
            <el-input v-model="variable.name" aria-label="变量名称" placeholder="变量名称" />
            <el-select v-model="variable.type" aria-label="变量类型">
              <el-option v-for="item in promptVariableTypes" :key="item.value"
                :value="item.value" :label="item.label" />
            </el-select>
            <el-checkbox v-model="variable.required">必填</el-checkbox>
            <el-button text @click="form.variables.splice(index, 1)">移除</el-button>
          </div>
          <div class="starter-actions">
            <el-button :disabled="busy || !form.content.trim()" @click="identifyVariables">识别正文变量</el-button>
            <el-button @click="form.variables.push({ name: '', type: 'string', required: true })">添加变量</el-button>
          </div>
        </div>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="busy" :disabled="generating" @click="emit('save')">保存草稿</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.field-hint { width: 100%; margin: .35rem 0 0; color: var(--muted, #526077); line-height: 1.5; }
.starter-actions, .variable-row { display: flex; flex-wrap: wrap; align-items: center; gap: .5rem; }
.starter-actions { width: 100%; margin-block: .35rem .55rem; }
.starter-actions .el-button + .el-button { margin-inline-start: 0; }
.prompt-generation, .variable-list { width: 100%; }
.variable-row { margin-block: .5rem; }
.variable-row .el-input, .variable-row .el-select { flex: 1 1 8rem; }
</style>
