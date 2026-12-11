<script setup lang="ts">
import { publicAnswerText } from "../../shared/public-answer";
import ErrorMessage from "../../shared/components/ErrorMessage.vue";
import { computed, onMounted, ref, watch } from "vue";
import { listMySessions } from "../../shared/api-session";
import type { SessionView } from "./demo-flow";

const emit = defineEmits<{ select: [row: SessionView]; create: [] }>();
const props = withDefaults(
  defineProps<{ appCode?: string; activeId: string; localRows?: SessionView[] }>(),
  { localRows: () => [] },
);

/** mock 契约行（mine=true 游标分页）+ 新建会话首次发送后回填的本地行（置顶）。 */
const rows = ref<SessionView[]>([]);
const query = ref("");
const allRows = computed(() => {
  const unique = new Map([...rows.value, ...props.localRows].map(row => [row.sessionId, row]));
  const search = query.value.trim().toLocaleLowerCase();
  return Array.from(unique.values()).sort((a, b) => b.lastActiveAt.localeCompare(a.lastActiveAt))
    .filter(row => publicAnswerText(row.title).toLocaleLowerCase().includes(search));
});
const nextBefore = ref<string | undefined>();
const loading = ref(false);
const error = ref("");

const formatTime = new Intl.DateTimeFormat(undefined, {year:"numeric",month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",hour12:false});
const timeLabel = (iso: string) => Number.isFinite(Date.parse(iso)) ? formatTime.format(new Date(iso)) : "";

async function loadMore() {
  if (loading.value) return;
  loading.value = true;
  error.value = "";
  try {
    const page = await listMySessions({ mine: true, before: nextBefore.value }, props.appCode);
    rows.value.push(...page.sessions);
    if (page.nextBefore && page.nextBefore === nextBefore.value) throw Error("分页未前进");
    nextBefore.value = page.nextBefore ?? undefined;

  } catch (e: any) {
    error.value = "会话列表暂时不可用，请重试。";
  } finally {
    loading.value = false;
  }
}
onMounted(loadMore);
watch([query, nextBefore, loading, error], () => {
  if (query.value.trim() && nextBefore.value && !loading.value && !error.value) void loadMore();
});

const select = (row: SessionView) => emit("select", row);
</script>
<template>
  <div class="session-list" data-kind="session-list">
    <div class="list-head">
      <strong>历史对话</strong>
      <el-button size="small" type="primary" plain @click="emit('create')">新建会话</el-button>
    </div>
    <el-input type="search" v-model="query" aria-label="搜索历史对话" placeholder="搜索历史对话" clearable />
    <ErrorMessage :error="error" /><el-button v-if="error" size="small" @click="loadMore">重试读取历史</el-button>
    <ul class="rows">
      <li v-for="row in allRows" :key="row.sessionId">
        <button
          type="button"
          :class="['row-item', { active: row.sessionId === props.activeId }]"
          @click="select(row)"
        >
          <span class="title">{{ publicAnswerText(row.title) || '新会话' }}</span>
          <span class="meta muted font-mono">{{ timeLabel(row.lastActiveAt) }}</span>
        </button>
      </li>
    </ul>
    <p v-if="!allRows.length && !loading" class="muted empty">{{ query ? "没有匹配的历史对话" : "暂无本人会话" }}</p>
    <el-button
      v-if="nextBefore"
      class="more"
      size="small"
      :loading="loading"
      @click="loadMore"
    >
      加载更多
    </el-button>
  </div>
</template>
<style scoped>
.session-list {
  display: flex;
  flex-direction: column;
  gap: var(--sp-2);
  font-size: var(--text-meta);
}
.list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.rows {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--sp-1);
}
.rows li {
  position: relative;
}
.row-item {
  width: 100%;
  display: grid;
  gap: var(--sp-1);
  padding: var(--sp-2);
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  color: var(--ink);
  cursor: pointer;
  text-align: left;
}
.row-item.active {
  border-color: var(--brand-primary);
  background: var(--nav-active-bg);
}
.row-item .title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.row-item .meta {
  font-size: var(--text-meta);
}
.more {
  align-self: flex-start;
}
.empty,
.error {
  margin: 0;
}
.error {
  color: var(--st-fail-text);
}
</style>
