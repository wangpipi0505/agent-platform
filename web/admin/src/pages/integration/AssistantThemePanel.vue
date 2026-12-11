<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from "vue";
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from "vue-router";
import { ElMessage, ElMessageBox } from "element-plus";
import { integrationClient } from "../../../../shared/api";
import { buildThemedEmbedHtml, normalizeAssistantBrand, resolveAssistantBrand, resolveAssistantMode, brandPalette, type AssistantBrand, type BrandIcon } from "../../../../shared/assistant-theme";
import { extractThemeFromImageFile } from "../../../../shared/assistant-theme-extract";
import { applyAssistantTheme, type AssistantThemeController } from "../../../../assistant.js/src/theme";
import { mountWidget, bubble } from "../../../../assistant.js/src/widget";
import { renderAssistantAnswer } from "../../../../shared/answer-html";
import type { Widget } from "../../../../assistant.js/src/types";
import { usePageOperation } from "../../usePageOperation";
import { actionError, nextRequestId, parseExperiences, type ExperienceView } from "./integration-console";
const props = defineProps<{
    appCode: string;
    appName?: string;
}>();
const { api, auth, current } = usePageOperation(), client = integrationClient(api);
const route = useRoute(), router = useRouter();
const view = ref<ExperienceView | null>(null), loading = ref(true), saving = ref(false), editing = ref(false), requestError = ref(""), readFailed = ref(false);
const baseline = ref<AssistantBrand>(normalizeAssistantBrand(undefined)), draft = ref<AssistantBrand>(baseline.value);
const actual = ref<AssistantBrand>(baseline.value), invalid = ref(""), extractError = ref(""), extracting = ref(false);
const stage = ref<HTMLElement | null>(null), sample = ref("welcome");
const system = window.matchMedia?.("(prefers-color-scheme: dark)");
const useDark = ref(!!system?.matches);
const syncSystem = () => { useDark.value = !!system?.matches; };
system?.addEventListener?.("change", syncSystem);
const icons: Record<BrandIcon, string> = { assistant: "星形", book: "书本", search: "搜索", message: "消息" };
let generation = 0, imageId = 0, readAbort: AbortController | undefined, widget: Widget | undefined, controller: AssistantThemeController | undefined;
const revision = computed(() => view.value?.revisions.at(-1));
const name = computed(() => props.appName || revision.value?.title || props.appCode);
const dirty = computed(() => editing.value && JSON.stringify(draft.value) !== JSON.stringify(baseline.value));
const resolved = computed(() => resolveAssistantBrand(actual.value, {}, name.value));
const palette = computed(() => brandPalette(resolved.value.theme.brandColor, resolveAssistantMode(resolved.value.theme, useDark.value)));
const snippet = computed(() => buildThemedEmbedHtml({ appCode: props.appCode, theme: actual.value.style === "custom" ? Object.fromEntries(Object.entries(actual.value).filter(([k]) => ["headerTitle", "brandColor", "mode", "launcherLabel"].includes(k))) : {} }));
const alive = (id: number) => id === generation && current();
function setDraft(value: AssistantBrand) { draft.value = { ...value }; }
function resetPreview() { controller?.dispose(); widget?.host.remove(); controller = undefined; widget = undefined; }
function resetEditor() { ++imageId; extracting.value = false; extractError.value = ""; editing.value = false; setDraft(baseline.value); invalid.value = ""; resetPreview(); sample.value = "welcome"; }
async function read() {
    const id = ++generation, code = props.appCode;
    readAbort?.abort();
    readAbort = new AbortController();
    resetEditor();
    view.value = null;
    baseline.value = normalizeAssistantBrand(undefined);
    setDraft(baseline.value);
    loading.value = !!code;
    readFailed.value = false;
    requestError.value = "";
    saving.value = false;
    if (!code)
        return;
    try {
        const data = await api<unknown>("/admin/apps/" + encodeURIComponent(code) + "/experiences", "GET", undefined, readAbort.signal);
        if (!alive(id))
            return;
        const next = parseExperiences(data, code);
        if (next.appCode !== code)
            throw Error("体验响应与当前应用不一致");
        const brand = normalizeAssistantBrand(next.revisions.at(-1)?.resultPresentation.assistantBrand);
        view.value = next;
        baseline.value = brand;
        setDraft(brand);
    }
    catch (e: any) {
        if (alive(id) && !(e.status === 404 && e.code === "CONFIG_REF_NOT_FOUND")) {
            readFailed.value = true;
            requestError.value = actionError(e);
        }
    }
    finally {
        if (alive(id))
            loading.value = false;
    }
}
watch(() => [props.appCode, route.query.environment], read, { immediate: true });
watch(draft, value => {
    try {
        const clean = { ...value };
        for (const key of ["headerTitle", "launcherLabel", "brandColor", "mode", "icon"] as const)
            if (!clean[key]?.trim())
                delete clean[key];
        actual.value = normalizeAssistantBrand(clean);
        invalid.value = "";
    }
    catch (e: any) {
        invalid.value = e.message;
    }
}, { deep: true, immediate: true, flush: "sync" });
const longPreviewTitle = "资料目录检索与归档服务助手（跨部门资料查询、历史版本核对、使用说明与共享目录维护工作区）";
function applyPreviewTheme() {
    const brand = sample.value === "long-title"
        ? { ...actual.value, style: "custom", headerTitle: longPreviewTitle }
        : actual.value;
    controller?.applyExperienceFallback({ resultPresentation: { assistantBrand: brand } }, name.value);
}
watch([actual, name, sample], applyPreviewTheme, { flush: "sync" });
function seed() {
    const preview = widget;
    if (!preview)
        return;
    preview.log.replaceChildren();
    preview.experience.hidden = true;
    preview.error.textContent = "";
    preview.connection.textContent = "";
    const answer = (question: string, reply: string) => {
        bubble(preview, question, "user");
        renderAssistantAnswer(bubble(preview, ""), reply);
    };
    if (sample.value === "followup") {
        answer("资料目录包含什么？", "示例目录分为使用指南、表单和常见问题。");
        answer("如何找到入门指南？", "进入「使用指南」，再按名称查找「入门指南」。");
        answer("能整理成两个步骤吗？", "1. 打开使用指南。\n2. 搜索入门指南。");
        return;
    }
    if (sample.value === "review") {
        bubble(preview, "请将示例资料移入归档目录。", "user");
        preview.connection.textContent = "正在等待有权限的确认人处理。";
        return;
    }
    if (sample.value === "error") {
        bubble(preview, "资料目录当前有多少条？", "user");
        preview.error.textContent = "暂时无法读取资料目录，请稍后重试。";
        return;
    }
    if (sample.value === "table") {
        const rows = Array.from({ length: 54 }, (_, index) => {
            const number = String(index + 1).padStart(3, "0");
            return `| ${number} | 资料目录使用指南 ${number} | 服务说明 | 中文 | 第 2 版 | 已归档 |`;
        });
        answer("按编号列出示例资料。", ["| 编号 | 名称 | 栏目 | 语言 | 版本 | 状态 |", "| --- | --- | --- | --- | --- | --- |", ...rows].join("\n"));
        return;
    }
    answer("这个助手能做什么？", "你可以先描述要查询的内容。可用能力由当前应用及权限决定。");
}
async function openEditor() {
    editing.value = true;
    if (baseline.value.style === "default")
        setDraft({ schemaVersion: 1, style: "custom" });
    await nextTick();
    if (!editing.value || !stage.value)
        return;
    widget = mountWidget({ autoLauncher: true, mount: stage.value });
    const frame = document.createElement("style");
    frame.textContent = ".drawer{position:absolute!important;inset:0 0 0 auto!important;max-width:100%!important;height:100%!important}.ball{position:absolute;bottom:8px;right:8px;visibility:hidden}";
    widget.root.append(frame);
    widget.drawer.style.display = "flex";
    widget.input.disabled = true;
    widget.send.disabled = true;
    for (const action of widget.drawer.querySelectorAll<HTMLButtonElement>("header button"))
        action.disabled = true;
    widget.ball?.setAttribute("tabindex", "-1");
    seed();
    controller = applyAssistantTheme(widget, {});
    applyPreviewTheme();
}
async function save() {
    if (!dirty.value || invalid.value || saving.value || readFailed.value || !auth.can("admin"))
        return false;
    const code = props.appCode, id = generation, r = revision.value, saved = actual.value;
    saving.value = true;
    requestError.value = "";
    const body = { title: r?.title || name.value, ...(r?.welcomeText ? { welcomeText: r.welcomeText } : {}), capabilityDescriptions: r?.capabilityDescriptions ?? [], promptRefs: r?.promptRefs ?? [], inputPresentation: r?.inputPresentation ?? {},
        resultPresentation: { ...r?.resultPresentation, assistantBrand: saved }, helpRefs: r?.helpRefs ?? [], requestId: nextRequestId() };
    try {
        if (view.value)
            await client.reviseExperience(code, { ...body, expectedRev: view.value.experienceRev });
        else
            await client.createExperience(code, body);
        if (!alive(id))
            return false;
        await read();
        if (readFailed.value)
            return false;
        ElMessage.success("品牌草稿已保存并回读。批准和激活后，新会话使用该版本。");
        return true;
    }
    catch (e) {
        if (alive(id))
            requestError.value = actionError(e);
        return false;
    }
    finally {
        if (alive(id))
            saving.value = false;
    }
}
async function leave() {
    if (saving.value)
        return false;
    if (!dirty.value)
        return true;
    try {
        await ElMessageBox.confirm("当前品牌更改尚未保存。关闭此对话框可继续编辑。", "离开品牌编辑", { confirmButtonText: "保存并离开", cancelButtonText: "放弃修改", distinguishCancelAndClose: true, closeOnHashChange: false, closeOnClickModal: false });
        return await save();
    }
    catch (e) {
        if (e === "cancel") {
            resetEditor();
            return true;
        }
        return false;
    }
}
onBeforeRouteLeave(leave);
onBeforeRouteUpdate(async (to, from) => to.fullPath === from.fullPath || await leave());
const beforeUnload = (e: BeforeUnloadEvent) => { if (dirty.value) {
    e.preventDefault();
    e.returnValue = "";
} };
window.addEventListener("beforeunload", beforeUnload);
defineExpose({ leave });
onBeforeUnmount(() => {
    generation++;
    imageId++;
    readAbort?.abort();
    system?.removeEventListener?.("change", syncSystem);
    window.removeEventListener("beforeunload", beforeUnload);
    resetPreview();
});
async function pickFile(e: Event) {
    const input = e.target as HTMLInputElement, file = input.files?.[0];
    input.value = "";
    if (!file)
        return;
    const key = ++imageId;
    extractError.value = "";
    extracting.value = true;
    try {
        const previewMode = resolveAssistantMode(resolved.value.theme, useDark.value);
        const res = await extractThemeFromImageFile(file, previewMode);
        if (key === imageId && editing.value)
            draft.value.brandColor = res.brand;
    }
    catch (e: any) {
        if (key === imageId)
            extractError.value = e.message;
    }
    finally {
        if (key === imageId)
            extracting.value = false;
    }
}
async function copy() { try {
    await navigator.clipboard.writeText(snippet.value);
    ElMessage.success("片段已复制");
}
catch {
    ElMessage.info("请选择并手动复制下方片段");
} }
</script>
<template>
<section class="brand" aria-label="助手样式">
  <h2>助手样式</h2>
  <p v-if="loading" role="status">正在读取体验修订…</p>
  <p v-if="requestError" role="alert">{{requestError}} <button v-if="readFailed" @click="read">重新读取</button></p>
  <template v-if="!loading && appCode && !readFailed">
    <p class="summary"><strong>{{baseline.style==='custom'?'已自定义':'平台默认'}}</strong> · {{name}}<span v-if="view"> · 体验修订 {{view.experienceRev}}</span></p>
    <p class="muted">外观可跳过。布局、排版与风险提示由平台统一维护。宿主实际效果待核对。</p>
    <el-button v-if="!editing" :disabled="!auth.can('admin')||view?.status==='DISABLED'" @click="openEditor">{{baseline.style==='custom'?'编辑品牌':'自定义品牌'}}</el-button>
    <div v-else class="brand-grid">
      <div class="fields">
        <h3>品牌草稿</h3>
        <template v-if="draft.style==='custom'">
          <label>助手名称<input v-model="draft.headerTitle" maxlength="64" :placeholder="name" /></label>
          <label>入口文字<input v-model="draft.launcherLabel" maxlength="16" placeholder="打开智能助手" /></label>
          <label>主色<div class="row"><input v-model="draft.brandColor" placeholder="#2459c4" /><input type="color" aria-label="选择主色" :value="palette.brandColor" @input="draft.brandColor=($event.target as HTMLInputElement).value" /></div></label>
          <div class="pair"><label>明暗<select aria-label="明暗" v-model="draft.mode"><option :value="undefined">继承系统</option><option value="auto">跟随系统</option><option value="light">浅色</option><option value="dark">深色</option></select></label>
          <label>图标<select aria-label="图标" v-model="draft.icon"><option :value="undefined">平台默认</option><option v-for="(label,key) in icons" :key="key" :value="key">{{label}}</option></select></label></div>
          <label class="check"><input type="checkbox" v-model="draft.allowHostOverrides" />允许宿主覆盖名称、入口文字、明暗和主色</label>
          <details><summary>本机提色与旧版接入</summary><p>PNG 或 JPEG，最大 5 MiB。只在浏览器中提取主色。</p><input type="file" aria-label="选择风格图" accept="image/png,image/jpeg" @change="pickFile"/><p v-if="extracting">正在提色…</p><p v-if="extractError" role="alert">{{extractError}}</p>
          <p>旧版底色、文字色、圆角、密度和左右位置在标准布局中不生效。原片段可留给旧 SDK。</p><el-button @click="copy">复制 init 片段</el-button><pre>{{snippet}}</pre></details>
          <el-button @click="setDraft({schemaVersion:1,style:'default'})">恢复平台默认</el-button>
        </template>
        <p v-else>保存后只清除品牌覆盖，欢迎语、能力和历史体验保持不变。<button @click="setDraft({...baseline,style:'custom'})">继续定制</button></p>
        <p v-if="invalid" role="alert">{{invalid}}。预览保留上一次有效值。</p>
        <div class="actions"><el-button type="primary" :disabled="!!invalid||!dirty||saving||!auth.can('admin')" @click="save">保存品牌草稿</el-button><el-button :disabled="saving" @click="resetEditor">取消</el-button></div>
      </div>
      <div class="preview"><h3>静态预览</h3><p class="muted">使用真实助手组件和示例内容，不出票或调用模型。</p>
        <label>预览内容<select aria-label="预览内容" v-model="sample" @change="seed"><option value="welcome">首答</option><option value="table">长表格</option><option value="followup">连续追问</option><option value="review">等待审批</option><option value="error">读取失败</option><option value="long-title">超长标题示例</option></select></label>
        <div ref="stage" class="stage"></div>
        <p>助手名称「{{resolved.theme.headerTitle}}」来自{{resolved.sources.headerTitle}}。入口「{{resolved.theme.launcherLabel}}」来自{{resolved.sources.launcherLabel}}。</p>
        <details><summary>查看颜色、明暗和图标的来源</summary>
          <dl class="brand-origins">
            <dt>主色</dt><dd>{{ palette.brandColor }} · {{ resolved.sources.brandColor }}</dd>
            <dt>明暗</dt><dd>{{ resolveAssistantMode(resolved.theme, useDark) === 'dark' ? '深色' : '浅色' }} · {{ resolved.sources.mode }}</dd>
            <dt>图标</dt><dd>{{ icons[resolved.icon] }} · {{ resolved.sources.icon }}</dd>
          </dl>
        </details>
        <p>实际主色 {{palette.brandColor}} · 文字 {{palette.textOn}} · 对比度 {{palette.ratio.toFixed(2)}}∶1<span v-if="palette.adjusted">（已自动修正，以便在面板上阅读）</span></p>
      </div>
    </div>
    <p v-if="view && !editing">继续前往 <button @click="router.push({query:{...route.query,panel:'experience'}})">体验审批</button> 或 <button @click="router.push({query:{...route.query,panel:'releases'}})">环境配置发布</button>。</p>
  </template>
</section>
</template>
<style scoped>
.brand-origins { display:grid; grid-template-columns:max-content 1fr; gap:4px 12px; }
.brand-origins dd { margin:0; }
.brand{min-width:0;color:var(--ink);font-size:14px}.brand h2{margin:0 0 .5rem}.brand h3{margin:0 0 .75rem}.summary{margin:.5rem 0}.muted{color:var(--muted)}.brand-grid{display:grid;grid-template-columns:minmax(240px,320px) minmax(300px,1fr);gap:20px;align-items:start;margin-top:18px}.fields,.preview{min-width:0}.brand label{display:grid;gap:4px;margin:0 0 10px}.brand input:not([type=checkbox]),.brand select{min-width:0;box-sizing:border-box;border:1px solid var(--line);border-radius:6px;background:var(--surface);color:var(--ink);font:inherit;padding:5px 8px;width:100%}.row,.pair,.actions{display:flex;gap:8px}.pair label{flex:1}.brand input[type=color]{width:42px}.brand .check{display:flex;align-items:center;font-size:13px}.stage{position:relative;isolation:isolate;min-height:360px;height:min(54vh,470px);overflow:hidden;border:1px solid var(--line);border-radius:8px;background:var(--surface-2)}.brand details{margin:10px 0}.brand pre{max-height:200px;overflow:auto;white-space:pre-wrap;overflow-wrap:anywhere}.brand [role=alert]{color:var(--el-color-danger)}.actions{margin-top:12px}.brand button:not(.el-button){background:transparent;border:0;color:var(--brand-primary);cursor:pointer}.preview p{font-size:13px}
@container (max-width:655px){.brand-grid{grid-template-columns:minmax(0,1fr)}}.brand{container-type:inline-size}
.stage{max-width:440px;border:0;outline:1px solid var(--line);outline-offset:-1px}.preview{padding-bottom:40px}@media(max-width:1199px){.stage{max-width:384px}}
</style>
