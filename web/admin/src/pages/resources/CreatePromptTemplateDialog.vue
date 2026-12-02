<script setup lang="ts">
import { ref, watch } from "vue";
import { ElMessage } from "element-plus";
import {
  promptPurposes,
  promptStarter,
  promptVariableTypes,
  withPromptVariables,
  type PromptPurpose,
  type PromptTemplateForm,
} from "./prompt-template-form";

const props = defineProps<{ modelValue: boolean; form: PromptTemplateForm; busy: boolean }>();
const emit = defineEmits<{
  (e: "update:modelValue", value: boolean): void;
  (e: "save"): void;
}>();
const purpose = ref<PromptPurpose>("reference_qa");
watch(() => props.modelValue, open => {
  if (open) purpose.value = "reference_qa";
});

function generateStarter() {
  if (props.form.content.trim()) return;
  const starter = promptStarter(purpose.value);
  props.form.content = starter.content;
  if (!props.form.name.trim()) props.form.name = starter.name;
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
    <el-form label-position="top" @submit.prevent="emit('save')">
      <el-form-item label="模板编码" required>
        <el-input v-model="form.code" maxlength="64" placeholder="例如 document_qa" />
        <p class="field-hint">应用用它引用模板。请填写租户内唯一的英文编码。</p>
      </el-form-item>
      <el-form-item label="模板名称" required>
        <el-input v-model="form.name" placeholder="例如 资料问答助手" />
      </el-form-item>
      <el-form-item label="模板内容" required>
        <div class="starter-actions">
          <el-select v-model="purpose" aria-label="模板用途" style="width: 10rem">
            <el-option
              v-for="item in promptPurposes"
              :key="item.value"
              :value="item.value"
              :label="item.label"
            />
          </el-select>
          <el-button :disabled="busy || Boolean(form.content.trim())" @click="generateStarter">生成初稿</el-button>
        </div>
        <el-input v-model="form.content" type="textarea" aria-label="模板内容" :rows="8"
          placeholder="告诉模型要做什么、依据什么、怎样输出，以及信息不足时怎么处理。" />
        <p class="field-hint">
          初稿可直接编辑。要生成另一份，先清空正文。保存后可试渲染，发布版本后供智能体引用。
        </p>
      </el-form-item>
      <el-form-item label="模板变量">
        <div class="variable-list">
          <p class="field-hint">
            普通对话模板可留空。正文需要额外的运行输入时，用
            <code v-pre>{{topic}}</code> 这样的占位符。变量名称须和运行输入键一致。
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
      <el-button type="primary" :loading="busy" @click="emit('save')">保存草稿</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.field-hint { width: 100%; margin: .35rem 0 0; color: var(--muted, #526077); line-height: 1.5; }
.starter-actions, .variable-row { display: flex; flex-wrap: wrap; align-items: center; gap: .5rem; }
.starter-actions { width: 100%; margin-block: .35rem .55rem; }
.starter-actions .el-button + .el-button { margin-inline-start: 0; }
.variable-list { width: 100%; }
.variable-row { margin-block: .5rem; }
.variable-row .el-input, .variable-row .el-select { flex: 1 1 8rem; }
</style>
