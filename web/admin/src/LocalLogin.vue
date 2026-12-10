<script setup lang="ts">
/**
 * U18 统一登录门户兜底（台账 v1.214）：门户身份缺失时的工作台本机登录表单。
 * 凭据校验走网关 /auth/login（门户接口不可达时按数据库映射鉴权，平台不保存门户口令）；
 * 成功后由会话层 install 平台票据、整体切换到工作台。失败提示统一不区分账号不存在/口令错（防枚举）。
 */
import { ref } from 'vue';
const props = defineProps<{ login: (username: string, password: string) => Promise<boolean>; notice?: string; busyHint?: string }>();
const username = ref('');
const password = ref('');
const busy = ref(false);
const fail = ref('');
async function submit() {
  if (!username.value.trim() || !password.value || busy.value) return;
  busy.value = true;
  fail.value = '';
  const ok = await props.login(username.value.trim(), password.value);
  busy.value = false;
  if (!ok) fail.value = props.notice || '登录失败，请检查账号与密码';
}
</script>
<template>
  <form class="local-login" data-testid="local-login" @submit.prevent="submit">
    <label class="ll-field">
      <span class="muted">账号</span>
      <input v-model="username" type="text" autocomplete="username" data-testid="local-login-username" />
    </label>
    <label class="ll-field">
      <span class="muted">密码</span>
      <input v-model="password" type="password" autocomplete="current-password" data-testid="local-login-password" />
    </label>
    <p v-if="fail" role="alert" data-testid="local-login-fail">{{ fail }}</p>
    <el-button type="primary" :disabled="!username.trim() || !password || busy" :loading="busy" native-type="submit" data-testid="local-login-submit">登录工作台</el-button>
  </form>
</template>
<style scoped>
.local-login{display:grid;gap:.6rem;margin-top:1rem}
.ll-field{display:grid;gap:.25rem}
.ll-field input{border:1px solid var(--line,#d0d7e2);border-radius:6px;padding:.45rem .6rem;background:transparent;color:inherit}
.local-login .el-button{justify-self:start}
</style>
