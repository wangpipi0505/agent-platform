<script setup lang="ts">
import { computed, onScopeDispose, ref, shallowRef } from "vue";
import { checkScope, combinedSignal, useApi, useAuth } from "../../../../shared/api";
import {
  bundleExportPath, bundleFiles, fetchBundleFile, readBundleReceipt,
  type BundleFile, type BundleProfile, type BundleReceipt, type BundleSource,
} from "../../../../shared/api-bundles";
import ErrorBanner from "../../../../shared/components/ErrorBanner.vue";

const props = defineProps<{ source: BundleSource }>();
const emit = defineEmits<{ close: [] }>();
const api = useApi();
const auth = useAuth();
const session = auth.snapshot();
const disposed = new AbortController();
onScopeDispose(() => disposed.abort());
const scope = { current: session.current, signal: combinedSignal(session.signal, disposed.signal) };
const profile = ref<BundleProfile>("lite");
const exporting = ref(false);
const downloading = ref<BundleFile>();
const error = ref("");
const receipt = shallowRef<BundleReceipt>();
const busy = computed(() => exporting.value || Boolean(downloading.value));

function updateVisibility(visible: boolean) {
  if (!visible) emit("close");
}

function showError(cause: unknown, fallback: string) {
  if (scope.signal.aborted || !scope.current()) return;
  error.value = cause instanceof Error ? cause.message : fallback;
}

async function exportBundle() {
  if (busy.value || receipt.value) return;
  const source = props.source;
  const target = profile.value;
  exporting.value = true;
  error.value = "";
  try {
    const value = await api<unknown>(bundleExportPath(source), "POST", { profile: target }, scope.signal);
    checkScope(scope);
    receipt.value = readBundleReceipt(value, source, target);
  } catch (cause) {
    showError(cause, "导出离线包失败");
  } finally {
    exporting.value = false;
  }
}

async function download(file: BundleFile) {
  if (busy.value || !receipt.value) return;
  downloading.value = file;
  error.value = "";
  try {
    const bytes = await fetchBundleFile(receipt.value, file, auth.token, scope);
    checkScope(scope);
    const url = URL.createObjectURL(bytes);
    try {
      const link = document.createElement("a");
      link.href = url;
      link.download = file;
      link.click();
    } finally {
      window.setTimeout(() => URL.revokeObjectURL(url), 0);
    }
  } catch (cause) {
    if (!scope.signal.aborted && scope.current() && (cause as { status?: number })?.status === 401) {
      auth.invalidate(session.generation);
    }
    showError(cause, "下载离线文件失败");
  } finally {
    downloading.value = undefined;
  }
}
</script>

<template>
  <el-dialog :model-value="true" :title="`导出离线包 · v${source.versionNo}`" width="min(640px, 94vw)" append-to-body
    @update:model-value="updateVisibility">
    <ErrorBanner v-if="error" :error="error" />
    <el-form v-if="!receipt" label-position="top">
      <el-form-item label="运行档位">
        <el-radio-group v-model="profile" :disabled="busy" aria-label="运行档位">
          <el-radio value="lite">lite</el-radio>
          <el-radio value="full">full</el-radio>
        </el-radio-group>
      </el-form-item>
    </el-form>
    <template v-else>
      <el-descriptions :column="1" label-width="120px" border class="bundle-receipt" aria-label="离线包回执">
        <el-descriptions-item label="运行档位">{{ receipt.profile }}</el-descriptions-item>
        <el-descriptions-item label="发布单号">{{ receipt.publishRequestNo }}</el-descriptions-item>
        <el-descriptions-item label="评测报告">{{ receipt.reportId }}</el-descriptions-item>
        <el-descriptions-item label="评测来源">{{ receipt.environment === "DEMO" ? "演示" : "真实" }}</el-descriptions-item>
        <el-descriptions-item label="候选摘要"><code>{{ receipt.candidateSha256 }}</code></el-descriptions-item>
        <el-descriptions-item label="发布标识"><code>{{ receipt.releaseId }}</code></el-descriptions-item>
        <el-descriptions-item label="内容摘要"><code>{{ receipt.contentDigest }}</code></el-descriptions-item>
        <el-descriptions-item label="归档 SHA-256"><code>{{ receipt.archiveSha256 }}</code></el-descriptions-item>
        <el-descriptions-item label="信任清单版本">{{ receipt.trustVersion }}</el-descriptions-item>
        <el-descriptions-item label="根公钥指纹"><code>{{ receipt.rootFingerprint }}</code></el-descriptions-item>
      </el-descriptions>
      <div class="bundle-files">
        <el-button v-for="file in bundleFiles" :key="file" :disabled="busy && downloading !== file"
          :loading="downloading === file" @click="download(file)">下载 {{ file }}</el-button>
      </div>
    </template>
    <template #footer>
      <el-button @click="emit('close')">{{ receipt ? "关闭" : "取消" }}</el-button>
      <el-button v-if="!receipt" type="primary" :loading="exporting" @click="exportBundle">导出离线包</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.bundle-receipt code { overflow-wrap: anywhere; }
.bundle-files { display: flex; flex-wrap: wrap; gap: var(--sp-2, 8px); margin-top: var(--sp-3, 12px); }
.bundle-files .el-button + .el-button { margin-left: 0; }
</style>
