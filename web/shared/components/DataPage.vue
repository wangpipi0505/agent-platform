<script setup lang="ts">
import { computed } from "vue";
import {
  provideDataPageColumns,
  useDataPageColumns,
  type DataPageColumnDef,
} from "../hooks/useDataPageColumns";

// F1-3（台账 §7.5 / 方案 §7.1 表格页四段高度模型）：
//   DataPage = flex column, height:100%
//   ├ 页头     auto（#header 插槽，样板页放 PageHeader——同步页名与刷新）
//   ├ 筛选区   auto（#filters 基础筛选常显 + #chips 已生效筛选 chip 回显 + #error 操作错误提示）
//   ├ 表格区   flex:1; min-height:0（唯一滚动点——页面放 el-table height="100%" 表体滚动表头固定；
//   │          非表格内容页面自行挂 .page-scroll，本组件不加第二层滚动，遵守"禁三级滚动容器"）
//   └ 分页/汇总 auto（钉底，20/50/100 单一规格，方案 §4 DataPage 行）
// U08（台账 v1.185 列表页规范 V2）扩展：
//   ① 分页 layout 增加页码跳转（jumper），默认含「共 N 条」（total 段）；
//   ② 列显隐配置：页面传 `columns`（key/label/locked）+ `storage-key`，本组件渲染
//      齿轮弹层（工具栏右侧固定）并 provide 可见性上下文，页面列 v-if 消费；
//      偏好存 localStorage（键 u08:cols:<storage-key>，规范"按页面键"），locked 关键列不可隐藏。
const props = withDefaults(
  defineProps<{
    /** 分页总数；null/undefined 隐藏分页行（详情/非列表用法） */
    total?: number | null;
    page?: number;
    pageSize?: number;
    /** 方案 §4：服务端分页 20/50/100 单一规格 */
    pageSizes?: number[];
    paginationLayout?: string;
    /** 列显隐登记表（提供即渲染列配置齿轮；key 与页面列 v-if 键一致） */
    columns?: DataPageColumnDef[];
    /** 列偏好 localStorage 页面键（columns 提供时必填） */
    storageKey?: string;
  }>(),
  {
    total: null,
    page: 1,
    pageSize: 20,
    pageSizes: () => [20, 50, 100],
    // U08：统一"共 N 条 + 20/50/100 + 页码跳转"（规范 §2 分页行）
    paginationLayout: "total, sizes, prev, pager, next, jumper",
  },
);
const emit = defineEmits<{
  (e: "update:page", value: number): void;
  (e: "update:pageSize", value: number): void;
}>();

const hasColumnConfig = computed(
  () => Array.isArray(props.columns) && props.columns.length > 0 && !!props.storageKey,
);
if (hasColumnConfig.value && props.columns && props.storageKey) {
  provideDataPageColumns(props.columns, props.storageKey);
}
const columnCtx = useDataPageColumns();

const showPagination = computed(
  () => typeof props.total === "number" && Number.isFinite(props.total),
);
function onPageChange(value: number) {
  emit("update:page", value);
}
function onSizeChange(value: number) {
  // 规格变更回到第一页（与旧页 @size-change="page = 1" 语义一致）
  emit("update:pageSize", value);
  emit("update:page", 1);
}
</script>

<template>
  <section class="data-page">
    <div class="data-page-head">
      <!-- 页头段：样板页放 PageHeader（title/subtitle/actions/refresh），本组件不复制其壳层联动逻辑 -->
      <slot name="header" />
      <!-- 错误提示通过 Message 显示，不占列表高度。 -->
      <slot name="error" />
    </div>
    <div v-if="$slots.filters || $slots.chips || hasColumnConfig" class="data-page-filters">
      <div v-if="$slots.filters || hasColumnConfig" class="data-page-filter-row">
        <slot name="filters" />
        <!-- U08 工具栏（规范 §2：右侧固定=列配置；刷新由页头承载）：
             列显隐齿轮弹层，选择持久化 localStorage 按页面键。 -->
        <div v-if="hasColumnConfig" class="data-page-tools">
          <el-popover placement="bottom-end" trigger="click" width="240">
            <template #reference>
              <el-button text class="data-page-col-gear" aria-label="列显示配置">列设置</el-button>
            </template>
            <div class="data-page-col-list">
              <el-checkbox
                v-for="def in columnCtx.defs"
                :key="def.key"
                :model-value="columnCtx.colVisible(def.key)"
                :disabled="def.locked"
                @change="columnCtx.toggleColumn(def.key)"
                >{{ def.label }}{{ def.locked ? "（固定）" : "" }}</el-checkbox
              >
              <el-button text size="small" class="data-page-col-reset" @click="columnCtx.resetColumns"
                >恢复默认</el-button
              >
            </div>
          </el-popover>
        </div>
      </div>
      <!-- 已生效筛选 chip 回显：折叠的高级筛选生效后仍可见、可单个移除 -->
      <div v-if="$slots.chips" class="data-page-chips">
        <slot name="chips" />
      </div>
    </div>
    <!-- 表格段：唯一滚动点。el-table height="100%"（表体滚动/表头固定）；
         页面放非表格内容时自行挂 .page-scroll。本层只保证 flex:1 + min-height:0。 -->
    <div class="data-page-body">
      <slot />
    </div>
    <div v-if="showPagination" class="data-page-footer">
      <el-pagination
        :current-page="page"
        :page-size="pageSize"
        :page-sizes="pageSizes"
        :total="total ?? 0"
        :layout="paginationLayout"
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </div>
  </section>
</template>

<style scoped>
/* 四段高度模型（方案 §7.1 高度铁律④）：只引用 tokens 变量（§7.2 只用 --sp-*） */
.data-page {
  height: 100%;
  display: flex;
  flex-direction: column;
  min-height: 0;
}
.data-page-head {
  flex-shrink: 0;
}
.data-page-filters {
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: var(--sp-2);
  margin-bottom: var(--sp-3);
}
.data-page-filter-row {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-3);
  align-items: center;
}
.data-page-tools {
  margin-inline-start: auto;
  flex: none;
}
.data-page-col-gear {
  font-size: var(--text-meta, 13px);
}
.data-page-col-list {
  display: flex;
  flex-direction: column;
  gap: var(--sp-2);
  align-items: flex-start;
}
.data-page-col-reset {
  align-self: flex-end;
}
.data-page-chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--sp-1);
  align-items: center;
}
.data-page-chips:empty {
  display: none;
}
/* 滚动体铁律：flex 子项必须 min-height:0（方案 §7.1 高度铁律③）；
   滚动交给表格自身（height="100%"），本层不产生第二条滚动条 */
.data-page-body {
  flex: 1;
  min-height: 0;
}
.data-page-footer {
  flex-shrink: 0;
  display: flex;
  justify-content: flex-end;
  padding-top: var(--sp-3);
}
</style>
