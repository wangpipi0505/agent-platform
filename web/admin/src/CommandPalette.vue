<script setup lang="ts">
// F1-2 全局命令面板（前端稿 §3.2/§4）：Ctrl+K/⌘K 唤起（AppShell 监听）、输入过滤
// pageAccess 条目（26 条全量，含非菜单参数页——按父模块路径跳转）、↑↓ 选择、
// Enter 跳转（router.push(path)）、Esc/点击遮罩关闭。样式只用 tokens 变量（F1-1 词表）。
// U11（卡面 §2.8 / 判据 U11-05）：数据源追加三组只读实体——智能体 /admin/apps、
// 技能 /admin/skills、运行 /admin/runs/page 最近 50 条（引擎 /v1/runs 的管理台投影，
// 与 RunList 同源）；结果分组（页面/智能体/技能/运行），键盘可达不变（↑↓/Enter/Esc）。
// 实体读权限沿用对应页面的 accessDecisionByKey 门（apps/skills/runs 三页）。
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from "vue";
import { useRouter } from "vue-router";
import { useApi } from "../../shared/api";
import { accessDecisionByKey, pageAccess, type PageAccessEntry } from "./page-access";

type EntityItem = {
  key: string;
  title: string;
  meta: string;
  path: string;
};
type PaletteGroup = {
  group: "页面" | "智能体" | "技能" | "运行";
  items: EntityItem[];
};

const props = defineProps<{ open: boolean }>();
const emit = defineEmits<{ close: [] }>();

const router = useRouter();
const api = useApi();
const query = ref("");
const active = ref(0);
const input = ref<HTMLInputElement | null>(null);

// —— 实体只读列表（打开面板时按需拉取一次；失败静默跳组，面板仍可用） ——
const apps = ref<EntityItem[]>([]);
const skills = ref<EntityItem[]>([]);
const runs = ref<EntityItem[]>([]);
const entityError = ref("");

const canReadApps = computed(() => accessDecisionByKey("apps").allow);
const canReadSkills = computed(() => accessDecisionByKey("skills").allow);
const canReadRuns = computed(() => accessDecisionByKey("runs").allow);

function normalize(row: any): any {
  return row && typeof row === "object" ? (row.data ?? row) : row;
}

async function loadEntities() {
  entityError.value = "";
  const jobs: Array<Promise<void>> = [];
  if (canReadApps.value && !apps.value.length) {
    jobs.push(
      api<any[]>("/admin/apps")
        .then((rows) => {
          const list = Array.isArray(rows) ? rows : Array.isArray(normalize(rows)) ? normalize(rows) : [];
          apps.value = list.slice(0, 50).map((row: any) => ({
            key: `app:${row.code ?? row.appCode}`,
            title: String(row.name ?? row.code ?? row.appCode ?? "未命名智能体"),
            meta: String(row.code ?? row.appCode ?? ""),
            path: `/apps/${encodeURIComponent(String(row.code ?? row.appCode ?? ""))}`,
          })).filter((item: EntityItem) => item.meta);
        })
        .catch(() => {
          entityError.value = "智能体列表不可用";
        }),
    );
  }
  if (canReadSkills.value && !skills.value.length) {
    jobs.push(
      api<any[]>("/admin/skills")
        .then((rows) => {
          const list = Array.isArray(rows) ? rows : Array.isArray(normalize(rows)) ? normalize(rows) : [];
          skills.value = list.slice(0, 50).map((row: any) => ({
            key: `skill:${row.code ?? row.skillCode}`,
            title: String(row.name ?? row.code ?? row.skillCode ?? "未命名技能"),
            meta: String(row.code ?? row.skillCode ?? ""),
            path: `/skills/${encodeURIComponent(String(row.code ?? row.skillCode ?? ""))}`,
          })).filter((item: EntityItem) => item.meta);
        })
        .catch(() => {
          entityError.value = entityError.value ? `${entityError.value}；技能列表不可用` : "技能列表不可用";
        }),
    );
  }
  if (canReadRuns.value && !runs.value.length) {
    jobs.push(
      api<{ items?: any[] }>("/admin/runs/page?page=1&size=50")
        .then((page) => {
          const list = Array.isArray(page?.items) ? page.items : [];
          runs.value = list.map((row: any) => ({
            key: `run:${row.runId}`,
            title: String(row.runId ?? ""),
            meta: `${row.appCode ?? ""}${row.status ? ` · ${row.status}` : ""}`,
            path: `/runs/${encodeURIComponent(String(row.runId))}`,
          })).filter((item: EntityItem) => item.title);
        })
        .catch(() => {
          entityError.value = entityError.value ? `${entityError.value}；运行列表不可用` : "运行列表不可用";
        }),
    );
  }
  await Promise.allSettled(jobs);
}

// —— 结果分组与过滤（页面标题/键/路径/分区 + 实体标题/编码/ID 前缀命中） ——
const pageResults = computed<PageAccessEntry[]>(() => {
  const q = query.value.trim().toLowerCase();
  const allowed = pageAccess.filter((entry) => accessDecisionByKey(entry.key).allow);
  if (!q) return allowed;
  return allowed.filter(
    (entry) =>
      entry.title.toLowerCase().includes(q) ||
      entry.key.toLowerCase().includes(q) ||
      entry.path.toLowerCase().includes(q) ||
      entry.area.toLowerCase().includes(q),
  );
});

function entityMatch(items: EntityItem[], q: string): EntityItem[] {
  if (!q) return items.slice(0, 8);
  return items.filter(
    (item) =>
      item.title.toLowerCase().includes(q) || item.meta.toLowerCase().includes(q),
  ).slice(0, 8);
}

const groups = computed<PaletteGroup[]>(() => {
  const q = query.value.trim().toLowerCase();
  const list: PaletteGroup[] = [];
  const pages = pageResults.value.map((entry) => ({
    key: `page:${entry.key}`,
    title: entry.title,
    meta: entry.area,
    path: entry.path,
  }));
  if (pages.length) list.push({ group: "页面", items: pages });
  const appItems = entityMatch(apps.value, q);
  if (appItems.length) list.push({ group: "智能体", items: appItems });
  const skillItems = entityMatch(skills.value, q);
  if (skillItems.length) list.push({ group: "技能", items: skillItems });
  const runItems = entityMatch(runs.value, q);
  if (runItems.length) list.push({ group: "运行", items: runItems });
  return list;
});

/** 扁平化可选条目（分组头不可选；↑↓/Enter 索引在扁平列表上，键盘可达不变）。 */
const flatItems = computed<EntityItem[]>(() => groups.value.flatMap((group) => group.items));

/** 渲染行：分组头 + 带扁平索引的可选条目（模板按此渲染，键盘索引与扁平列表一致）。 */
type PaletteRow =
  | { kind: "group"; label: string }
  | { kind: "item"; item: EntityItem; index: number };
const paletteRows = computed<PaletteRow[]>(() => {
  const out: PaletteRow[] = [];
  let index = 0;
  for (const group of groups.value) {
    out.push({ kind: "group", label: group.group });
    for (const item of group.items) out.push({ kind: "item", item, index: index++ });
  }
  return out;
});

watch(
  () => props.open,
  (open) => {
    if (!open) return;
    query.value = "";
    active.value = 0;
    void loadEntities();
    void nextTick(() => input.value?.focus());
  },
);
watch([query, flatItems], () => {
  active.value = 0;
});

function move(step: number) {
  const max = flatItems.value.length;
  if (!max) return;
  active.value = (active.value + step + max) % max;
}

function go(index = active.value) {
  const entry = flatItems.value[index];
  if (!entry) return;
  emit("close");
  void router.push(entry.path);
}

// Esc 关闭不依赖输入框焦点（键盘可达：焦点落在列表/遮罩时同样生效）
function onWindowKey(event: KeyboardEvent) {
  if (props.open && event.key === "Escape") emit("close");
}
onMounted(() => window.addEventListener("keydown", onWindowKey));
onUnmounted(() => window.removeEventListener("keydown", onWindowKey));
</script>

<template>
  <Teleport to="body">
    <div v-if="open" class="palette-mask" @click.self="emit('close')">
      <div class="palette" role="dialog" aria-label="命令面板" aria-modal="true">
        <input
          ref="input"
          v-model="query"
          class="palette-input"
          type="text"
          placeholder="搜索页面、智能体、技能、运行…"
          aria-label="搜索页面、智能体、技能、运行"
          @keydown.down.prevent="move(1)"
          @keydown.up.prevent="move(-1)"
          @keydown.enter.prevent="go()"
          @keydown.esc.prevent="emit('close')"
        />
        <ul class="palette-list">
          <template v-for="(row, ri) in paletteRows" :key="row.kind === 'group' ? `g:${row.label}` : row.item.key">
            <li v-if="row.kind === 'group'" class="palette-group" role="presentation">
              <span class="p-group-label">{{ row.label }}</span>
            </li>
            <li
              v-else
              :class="{ active: row.index === active }"
              @mouseenter="active = row.index"
              @click="go(row.index)"
            >
              <span class="p-title">{{ row.item.title }}</span>
              <span class="p-area">{{ row.item.meta }}</span>
              <span class="p-path">{{ row.item.path }}</span>
            </li>
          </template>
          <li v-if="!flatItems.length" class="palette-empty">无匹配条目</li>
        </ul>
        <div class="palette-hint">
          {{ flatItems.length ? "↑↓ 选择 · Enter 跳转 · Esc 关闭" : entityError || "输入以搜索页面与实体" }}
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.palette-mask {
  position: fixed;
  inset: 0;
  z-index: 2000;
  display: flex;
  justify-content: center;
  align-items: flex-start;
  padding: 15vh var(--sp-4) 0;
  background: var(--el-mask-color, color-mix(in srgb, var(--text-primary) 40%, transparent));
}
.palette {
  width: min(90vw, 40rem);
  background: var(--bg-surface-1);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius);
  box-shadow: var(--elev-3);
  overflow: hidden;
}
.palette-input {
  width: 100%;
  padding: var(--sp-3) var(--sp-4);
  font-size: var(--text-body);
  color: var(--text-primary);
  background: var(--bg-surface-2);
  border: 0;
  border-bottom: 1px solid var(--border-subtle);
}
.palette-input:focus {
  outline: none;
  border-bottom-color: var(--brand);
}
.palette-list {
  list-style: none;
  margin: 0;
  padding: var(--sp-2);
  max-height: 16rem;
  overflow-y: auto;
}
.palette-list li {
  display: flex;
  align-items: baseline;
  gap: var(--sp-2);
  padding: var(--sp-2) var(--sp-3);
  border-radius: var(--radius);
  cursor: pointer;
}
.palette-list li.active {
  background: var(--brand-subtle);
}
li.palette-group {
  cursor: default;
  padding: var(--sp-2) var(--sp-3) 0;
}
.p-group-label {
  font-size: var(--text-meta);
  color: var(--text-tertiary);
  letter-spacing: 0.08em;
}
li.palette-empty {
  cursor: default;
  color: var(--text-tertiary);
}
.p-title {
  color: var(--text-primary);
}
.p-area,
.p-path {
  font-size: var(--text-meta);
  color: var(--text-tertiary);
}
.p-path {
  margin-left: auto;
  font-family: var(--font-mono);
}
.palette-hint {
  padding: var(--sp-2) var(--sp-4);
  font-size: var(--text-meta);
  color: var(--text-tertiary);
  border-top: 1px solid var(--border-subtle);
}
</style>
