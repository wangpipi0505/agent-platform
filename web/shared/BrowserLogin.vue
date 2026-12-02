<script setup lang="ts">
import ErrorMessage from "./components/ErrorMessage.vue";
import { onMounted, ref } from "vue";
import { getBrowserChallenge, loginBrowser, type BrowserChallenge } from "./browser-portal";

const emit = defineEmits<{ signedIn: [] }>();
const username = ref("");
const password = ref("");
const code = ref("");
const challenge = ref<BrowserChallenge>();
const pending = ref(false);
const message = ref("");

async function refreshChallenge() {
  challenge.value = undefined;
  code.value = "";
  try {
    challenge.value = await getBrowserChallenge();
  } catch (error) {
    message.value = error instanceof Error ? error.message : "无法加载验证码，请重试";
  }
}

async function submit() {
  if (!challenge.value || pending.value) return;
  pending.value = true;
  message.value = "";
  try {
    await loginBrowser(username.value, password.value, code.value, challenge.value.challengeId);
    emit("signedIn");
  } catch (error) {
    message.value = error instanceof Error ? error.message : "登录失败，请重试";
    await refreshChallenge();
  } finally {
    password.value = "";
    pending.value = false;
  }
}

onMounted(refreshChallenge);
</script>

<template>
  <form class="browser-login" @submit.prevent="submit">
    <label>账号 <input v-model.trim="username" name="username" autocomplete="username" maxlength="128" required /></label>
    <label>密码 <input v-model="password" name="password" type="password" autocomplete="current-password" maxlength="256" required /></label>
    <label v-if="challenge?.enabled">
      验证码
      <span class="challenge">
        <input v-model.trim="code" name="code" autocomplete="off" maxlength="32" required />
        <button type="button" aria-label="换一张验证码" :disabled="pending" @click="refreshChallenge">
          <img :src="'data:image/jpeg;base64,' + challenge.image" alt="验证码" />
        </button>
      </span>
    </label>
    <ErrorMessage :error="message" />
    <el-button v-if="!challenge && message" native-type="button" @click="refreshChallenge">重试</el-button>
    <el-button v-else type="primary" native-type="submit" :disabled="!challenge" :loading="pending">登录</el-button>
  </form>
</template>

<style scoped>
.browser-login { display: grid; gap: .95rem; margin-top: 1.25rem; }
.browser-login label { display: grid; gap: .375rem; font-weight: 500; }
.browser-login input { box-sizing: border-box; min-width: 0; width: 100%; min-height: 2.5rem;
  border: 1px solid var(--el-border-color); border-radius: var(--el-border-radius-base);
  padding: .45rem .7rem; background: var(--el-fill-color-blank); color: var(--el-text-color-primary); font: inherit; }
.browser-login input:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 1px; }
.browser-login .challenge { display: grid; grid-template-columns: minmax(0,1fr) auto; gap: .5rem; }
.challenge button { padding: 0; border: 1px solid var(--el-border-color); border-radius: var(--el-border-radius-base);
  background: var(--el-fill-color-blank); cursor: pointer; }
.challenge img { display: block; width: 7rem; height: 2.5rem; object-fit: contain; }
.browser-login .error { color: var(--el-color-danger); margin: 0; }
</style>
