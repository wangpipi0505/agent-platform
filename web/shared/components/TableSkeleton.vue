<script setup lang="ts">
// U08（台账 v1.185 列表页规范 V2 加载态行）：表格区骨架屏——首次加载与筛选切换期间
// 占位表格区。行模板=表头条 + N 行 × 4 段列宽（默认 5 行，卡面"el-skeleton 行模板 ×5"）；
// 距离/颜色只取 tokens 变量；aria-busy 声明加载中，供读屏可感知。
withDefaults(defineProps<{ rows?: number }>(), { rows: 5 });
</script>

<template>
  <div class="table-skeleton" role="status" aria-busy="true" aria-label="列表加载中">
    <el-skeleton animated :rows="0">
      <template #template>
        <el-skeleton-item variant="text" class="skeleton-head" />
        <div v-for="row in rows" :key="row" class="skeleton-row">
          <el-skeleton-item variant="text" class="skeleton-cell is-identity" />
          <el-skeleton-item variant="text" class="skeleton-cell is-tag" />
          <el-skeleton-item variant="text" class="skeleton-cell is-wide" />
          <el-skeleton-item variant="text" class="skeleton-cell is-time" />
        </div>
      </template>
    </el-skeleton>
  </div>
</template>

<style scoped>
.table-skeleton {
  padding: var(--sp-2) 0;
}
.skeleton-head {
  display: block;
  height: 14px;
  width: 72%;
  margin-bottom: var(--sp-3);
}
.skeleton-row {
  display: flex;
  align-items: center;
  gap: var(--sp-4);
  padding: var(--sp-2) 0;
}
.skeleton-row + .skeleton-row {
  border-top: 1px solid var(--line);
}
/* 列宽比例模拟典型列表：标识列/状态标签列/宽说明列/时间列 */
.skeleton-cell.is-identity {
  width: 18%;
  height: 14px;
}
.skeleton-cell.is-tag {
  width: 8%;
  height: 14px;
}
.skeleton-cell.is-wide {
  flex: 1;
  height: 14px;
}
.skeleton-cell.is-time {
  width: 14%;
  height: 14px;
}
</style>
