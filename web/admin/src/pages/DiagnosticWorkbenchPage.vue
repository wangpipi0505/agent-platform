<script setup lang="ts">
import { computed, onScopeDispose, reactive, ref, shallowRef } from "vue";
import { checkScope, combinedSignal, useApi, useAuth } from "../../../shared/api";
import ErrorBanner from "../../../shared/components/ErrorBanner.vue";
import { usePageTitle } from "../usePageOperation";

interface Receipt {
  importId: string;
  reportId: string;
  profile: "redacted" | "full" | "custom";
  trust: "SIGNED" | "UNSIGNED_CONFIRMED";
}
type Detail = Receipt & { report: { run?: { runId?: string } }; files: { path: string; sha256: string }[] };
interface Candidate {
  code: string;
  title: string;
  confidence: number;
  evidence: { path: string; value: string | number | boolean | null }[];
  suggestions: string[];
}
type Analysis = { rulesVersion: string; top1: Candidate | null; candidates: Candidate[] };
type Conclusion = { importId: string; revision: number; conclusion: Record<string, unknown> | null };

usePageTitle(() => "离线诊断");
const api = useApi();
const auth = useAuth();
const session = auth.snapshot();
const disposed = new AbortController();
onScopeDispose(() => disposed.abort());
const signal = combinedSignal(session.signal, disposed.signal)!;
const source = ref("");
const id = ref("");
const file = shallowRef<File>();
const confirmUnsigned = ref(false);
const busy = ref(false);
const error = ref("");
const detail = shallowRef<Detail>();
const analysis = shallowRef<Analysis>();
const conclusion = shallowRef<Conclusion>();
const loadedPath = ref("");
const review = reactive({ assessment: "NEEDS_REVIEW", candidateCode: "", note: "", workOrderRef: "" });
let submission: { contents: string; requestId: string } | undefined;

const validSource = computed(() => /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/.test(source.value.trim()));
const validId = computed(() => /^di_[a-f0-9]{32}$/.test(id.value.trim()));
const candidate = computed(() => analysis.value?.top1);
const profileName = { redacted: "默认脱敏", full: "完整档", custom: "自定义脱敏" };

function sourcePath() {
  return `/admin/diagnostics/sources/${encodeURIComponent(source.value.trim())}/imports`;
}

function selectArchive(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0];
  confirmUnsigned.value = false;
}

async function run(work: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  try {
    await work();
  } catch (caught) {
    if (session.current() && !signal.aborted) {
      error.value = caught instanceof Error ? caught.message : "诊断请求未完成";
    }
  } finally {
    busy.value = false;
  }
}

async function binaryRequest(path: string, body?: File) {
  checkScope(session);
  signal.throwIfAborted();
  const response = await fetch(path, {
    method: body ? "POST" : "GET",
    body,
    headers: {
      Authorization: `Bearer ${auth.token}`,
      ...(body ? { "Content-Type": "application/zip" } : {}),
    },
    signal,
    credentials: "omit",
  });
  checkScope(session);
  signal.throwIfAborted();
  if (!response.ok) {
    const failure = await response.json().catch(() => null);
    if (response.status === 401) auth.invalidate(session.generation);
    throw new Error(failure?.message || `请求失败（${response.status}）`);
  }
  return response;
}

async function load(path: string) {
  detail.value = undefined;
  analysis.value = undefined;
  conclusion.value = undefined;
  loadedPath.value = "";
  submission = undefined;
  const [report, ranking, latest] = await Promise.all([
    api<Detail>(path), api<Analysis>(`${path}/analysis`), api<Conclusion>(`${path}/conclusion`),
  ]);
  checkScope(session);
  detail.value = report;
  analysis.value = ranking;
  conclusion.value = latest;
  loadedPath.value = path;
  review.assessment = latest.conclusion?.assessment === "CONFIRMED" ? "CONFIRMED" : "NEEDS_REVIEW";
  review.candidateCode = String(latest.conclusion?.candidateCode ?? ranking.top1?.code ?? "");
  review.note = String(latest.conclusion?.note ?? "");
  review.workOrderRef = String(latest.conclusion?.workOrderRef ?? "");
}

function upload() {
  return run(async () => {
    const selected = file.value;
    if (!selected || !validSource.value) return;
    if (selected.size > 32 * 1024 * 1024) throw new Error("归档超过 32 MiB");
    const path = sourcePath();
    const digestBytes = new Uint8Array(await crypto.subtle.digest("SHA-256", await selected.arrayBuffer()));
    const digest = Array.from(digestBytes, byte => byte.toString(16).padStart(2, "0")).join("");
    const response = await binaryRequest(`${path}?archiveSha256=${digest}&confirmUnsigned=${confirmUnsigned.value}`, selected);
    const receipt = (await response.json()).data as Receipt;
    checkScope(session);
    id.value = receipt.importId;
    await load(`${path}/${encodeURIComponent(receipt.importId)}`);
  });
}

function openReport() {
  return run(() => load(`${sourcePath()}/${encodeURIComponent(id.value.trim())}`));
}

function saveConclusion() {
  return run(async () => {
    if (!conclusion.value) return;
    const command = {
      expectedRevision: conclusion.value.revision,
      assessment: review.assessment,
      ...(review.candidateCode ? { candidateCode: review.candidateCode } : {}),
      ...(review.note.trim() ? { note: review.note.trim() } : {}),
      ...(review.workOrderRef.trim() ? { workOrderRef: review.workOrderRef.trim() } : {}),
    };
    const contents = JSON.stringify(command);
    if (!submission || submission.contents !== contents) submission = { contents, requestId: crypto.randomUUID() };
    conclusion.value = await api<Conclusion>(`${loadedPath.value}/conclusion`, "PUT",
      { ...command, requestId: submission.requestId });
    submission = undefined;
  });
}

function downloadConclusion() {
  return run(async () => {
    const current = conclusion.value;
    if (!current?.revision) return;
    const response = await binaryRequest(`${loadedPath.value}/conclusion/exports/${current.revision}`);
    const url = URL.createObjectURL(await response.blob());
    try {
      checkScope(session);
      signal.throwIfAborted();
      const anchor = document.createElement("a");
      anchor.href = url;
      anchor.download = `diagnostic-conclusion-${current.importId}-v${current.revision}.zip`;
      anchor.click();
    } finally {
      window.setTimeout(() => URL.revokeObjectURL(url), 0);
    }
  });
}
</script>

<template>
  <div class="diagnostic-workbench">
    <ErrorBanner v-if="error" :error="error" />
    <el-card>
      <div class="intake">
        <el-form label-position="top" :disabled="busy">
          <el-form-item label="诊断来源"><el-input v-model="source" maxlength="64" /></el-form-item>
          <el-form-item label="诊断归档">
            <input type="file" aria-label="诊断归档" accept=".zip,application/zip" @change="selectArchive" />
          </el-form-item>
          <el-form-item>
            <el-checkbox v-model="confirmUnsigned">确认导入未签名归档</el-checkbox>
          </el-form-item>
          <el-button type="primary" :disabled="!validSource || !file" :loading="busy" @click="upload">导入归档</el-button>
        </el-form>
        <el-form label-position="top" :disabled="busy" @submit.prevent="openReport">
          <el-form-item label="导入编号"><el-input v-model="id" maxlength="35" /></el-form-item>
          <el-button native-type="submit" :disabled="!validSource || !validId">查看报告</el-button>
        </el-form>
      </div>
    </el-card>

    <template v-if="detail && analysis">
      <el-card>
        <template #header>
          <div class="report-heading">
            <span>{{ detail.reportId }}</span>
            <el-tag :type="detail.trust === 'SIGNED' ? 'success' : 'warning'">
              {{ detail.trust === "SIGNED" ? "签名已验证" : "未签名已确认" }}
            </el-tag>
          </div>
        </template>
        <el-descriptions :column="2">
          <el-descriptions-item label="导入编号">{{ detail.importId }}</el-descriptions-item>
          <el-descriptions-item label="脱敏档">{{ profileName[detail.profile] }}</el-descriptions-item>
          <el-descriptions-item label="规则版本">{{ analysis.rulesVersion }}</el-descriptions-item>
          <el-descriptions-item v-if="detail.report.run?.runId" label="运行标识">{{ detail.report.run?.runId }}</el-descriptions-item>
        </el-descriptions>
        <template v-if="candidate">
          <h2>{{ candidate.title }}</h2>
          <p>置信度 {{ Math.round(candidate.confidence * 100) }}%</p>
          <el-table :data="candidate.evidence" size="small">
            <el-table-column label="报告位置" prop="path" />
            <el-table-column label="证据" prop="value" />
          </el-table>
          <ul v-if="candidate.suggestions.length">
            <li v-for="suggestion in candidate.suggestions" :key="suggestion">{{ suggestion }}</li>
          </ul>
        </template>
        <el-empty v-else description="现有证据不足以确定根因" :image-size="62" />
        <el-collapse v-if="Array.isArray(detail.files) && detail.files.length">
          <el-collapse-item title="归档文件完整性" name="materials">
            <el-table :data="detail.files" size="small">
              <el-table-column label="文件" prop="path" />
              <el-table-column label="SHA-256" prop="sha256" />
            </el-table>
          </el-collapse-item>
        </el-collapse>
      </el-card>

      <el-card v-if="conclusion">
        <template #header><h2>人工结论</h2></template>
        <el-form label-position="top" :disabled="busy" @submit.prevent="saveConclusion">
          <div class="review-fields">
            <el-form-item label="结论状态">
              <el-select v-model="review.assessment">
                <el-option label="待核对" value="NEEDS_REVIEW" />
                <el-option label="已确认" value="CONFIRMED" />
              </el-select>
            </el-form-item>
            <el-form-item label="根因">
              <el-select v-model="review.candidateCode" clearable>
                <el-option v-for="item in analysis.candidates" :key="item.code" :label="item.title" :value="item.code" />
              </el-select>
            </el-form-item>
            <el-form-item label="授权工单引用"><el-input v-model="review.workOrderRef" maxlength="128" /></el-form-item>
          </div>
          <el-form-item label="核对记录"><el-input v-model="review.note" type="textarea" maxlength="2000" /></el-form-item>
          <el-button type="primary" native-type="submit">保存结论</el-button>
          <el-button :disabled="!conclusion.revision" @click="downloadConclusion">下载签名结论</el-button>
        </el-form>
      </el-card>
    </template>
  </div>
</template>

<style scoped>
.diagnostic-workbench { display: grid; gap: 16px; }
.intake, .review-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 240px), 1fr)); gap: 20px; }
.report-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; overflow-wrap: anywhere; }
h2 { font-size: 16px; margin: 0 0 10px; }
</style>
