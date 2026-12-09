<script lang="ts">
// U11（卡面 §2.1）：PageError 恢复为持久错误位——页面级操作错误渲染为 ErrorBanner
// 吸顶横幅（主文案中文、traceId 收详情折叠可复制），不再退化为 toast；
// 成功提示与轻提示仍走 ErrorMessage（toast）。
export { default } from "../../shared/components/ErrorBanner.vue";
</script>
