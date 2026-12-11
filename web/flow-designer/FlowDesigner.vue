<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount, watch } from "vue";
import { History } from "@antv/x6-plugin-history";
import { Graph } from "@antv/x6";
import { mergeGraph, splitGraph, type Definition } from "./transform";
import { readDraft, writeDraft } from "../shared/drafts";
import NodeProperties from "./NodeProperties.vue";
import {
  nodeTypes,
  nodeIssues,
  typeVisual,
  padBoxes,
  nextFreePosition,
  freePositionNear,
} from "./node-metadata";
const props = defineProps<{
  definition: Definition;
  appCode?:string;
  bizCategory?:string;
  layout: any;
  states?: Record<string, string>;
  /** UIF-A2：运行节点明细（output 等），供边数据量标签；与 states 同源自状态接口。 */
  runNodes?: any[];
  readOnly?: boolean;
  locked?: boolean;
  draftKey?: string;
  draftRev?: number;
  catalogs?: { models: any[]; skills: any[]; templates: any[] };
}>();
const emit = defineEmits<{ save: [value: any]; dirty:[dirty:boolean] }>();
const host = ref<HTMLElement>();
const graphHost = ref<HTMLElement>();
const selected = ref<any>();
const selectedData = ref<any>();
const propertyPanel = ref<InstanceType<typeof NodeProperties>>();
const metadata = ref<any>(JSON.parse(JSON.stringify(props.definition)));
const issues = ref<{ nodeId?: string; message: string }[]>([]);
const error = ref("");
const recoverable = ref(readDraft(props.draftKey, props.draftRev));
let draftTimer: ReturnType<typeof setTimeout>;
let graph: Graph;
let loading = false;
let observer: ResizeObserver;
let baseline = "";
function load(definition = props.definition, layout = props.layout, asBaseline = true) {
  loading = true;
  metadata.value = JSON.parse(JSON.stringify(definition));
  selected.value = null;
  selectedData.value = null;
  if (graph) {
    graph.fromJSON(mergeGraph(definition, layout));
    applyAllTypeVisuals();
  }
  loading = false;
  if (!graph) return;
  const snapshot = JSON.stringify(splitGraph(graph.toJSON(), metadata.value));
  if (asBaseline) baseline = snapshot;
  emit("dirty", baseline !== snapshot);
}
function selectNode(node: any) {
  if (
    selected.value?.id !== node.id &&
    propertyPanel.value &&
    !propertyPanel.value.flush()
  )
    return;
  selected.value = node;
  selectedData.value = JSON.parse(JSON.stringify(node.getData()));
}
function add(type: string, pos?: { x: number; y: number }) {
  if (propertyPanel.value && !propertyPanel.value.flush()) return;
  const id = "n_" + crypto.randomUUID().slice(0, 8);
  const cell = mergeGraph(
    {
      ...props.definition,
      nodes: [
        {
          id,
          type,
          name: nodeTypes.find((n) => n.type === type)?.label || type,
        },
      ],
      edges: [],
    },
    {},
  ).cells[0];
  // U06：落点优先；下拉添加时全局扫描找首个不重叠网格位（碰撞几何见 node-metadata 纯函数层）。
  // S7 修复（走查二轮）：下拉绑定改单参 lambda——EP el-dropdown emit 附带的第二参数（含 vnode 的
  // 内部对象）会被本函数第二形参 pos 吸收并写入 cell.position，X6 以之做变换计算 → 主线程冻结。
  (cell as any).position = pos || nextFreePosition(nodeBoxes());
  const node = graph.addNode(cell);
  applyTypeVisual(node, type);
  selectNode(node);
  graph.zoomToFit({ maxScale: 1, padding: 40 });
}
// U06：画布既有节点占位盒（外扩 40px 间距）——避让扫描数据源
function nodeBoxes(excludeId?: string) {
  return graph ? padBoxes(graph.getNodes().filter((n) => n.id !== excludeId).map((n) => n.getBBox())) : [];
}
// U06：节点类型视觉——描边色 + 标签前缀字形（仅显示层；数据 name/type 不变）
function applyTypeVisual(node: any, type?: string) {
  const t = type || node?.getData()?.type || "";
  const visual = typeVisual(t);
  if (!visual.color) return;
  node.setAttrs({ body: { stroke: visual.color, strokeWidth: 1.5 } });
  const label = node.getAttrs()?.label?.text as string | undefined;
  const bare = (label || "").replace(/^[^ ]+ /, "");
  if (!bare.startsWith(visual.glyph)) {
    const name = node.getData()?.name || bare || type;
    node.setAttrs({ label: { text: `${visual.glyph} ${name}` } });
  }
}
function applyAllTypeVisuals() {
  if (!graph) return;
  for (const n of graph.getNodes()) applyTypeVisual(n, n.getData()?.type);
}
// U06：调色板拖放落点——drop 事件坐标转画布局部坐标并吸附 16px 网格；落点撞既有节点时就近避让
function onDrop(e: DragEvent) {
  if (props.readOnly || !graph) return;
  const type = e.dataTransfer?.getData("node-type") || "";
  if (!type) return;
  const local = graph.clientToLocal({ x: e.clientX, y: e.clientY });
  const snapped = { x: Math.round(local.x / 16) * 16, y: Math.round(local.y / 16) * 16 };
  add(type, freePositionNear(nodeBoxes(), snapped));
}
function onPaletteDragStart(e: DragEvent, type: string) {
  e.dataTransfer?.setData("node-type", type);
  if (e.dataTransfer) e.dataTransfer.effectAllowed = "copy";
}
function currentDraft() {
  if (propertyPanel.value && !propertyPanel.value.flush()) {
    error.value = "请先修正当前节点参数";
    return;
  }
  const value = splitGraph(graph.toJSON(), metadata.value);
  issues.value = nodeIssues(value.definition);
  error.value = "";
  if (!issues.value.length) return value;
}
function save() {
  const draft = currentDraft();
  if (draft) emit("save", draft);
}
function update(data: any) {
  if (!selected.value || data.id !== selected.value.id) return;
  selected.value.setData(data, { overwrite: true });
  const visual = typeVisual(data.type || selected.value.getData()?.type || "");
  selected.value.setAttrs({
    label: { text: `${visual.glyph} ${data.name || data.type}` },
    body: { stroke: "var(--st-wait)", strokeWidth: 2 },
  });
  metadata.value.nodes = graph.getNodes().map((n) => n.getData());
}
function focusNode(id?: string) {
  if (!id) return;
  const node = graph.getCellById(id);
  if (node?.isNode()) {
    selectNode(node);
    graph.centerCell(node);
    node.setAttrs({ body: { stroke: "var(--st-fail)", strokeWidth: 3 } });
  }
}
function persistDraft() {
  if (loading || props.readOnly || !props.draftKey || !graph) return;
  try {
    writeDraft(props.draftKey!, props.draftRev!, {
      graph: graph.toJSON(),
      definition: metadata.value,
    });
  } catch {
    error.value = "本地草稿空间不足，请及时保存";
  }
}
function remember() {
  if (loading || props.readOnly || !graph) return;
  emit("dirty", JSON.stringify(splitGraph(graph.toJSON(),metadata.value)) !== baseline);
  if (!props.draftKey) return;
  clearTimeout(draftTimer);
  draftTimer = setTimeout(persistDraft, 400);
}
function recover() {
  if (!recoverable.value) return;
  metadata.value = recoverable.value.definition || metadata.value;
  graph.fromJSON(recoverable.value.graph || recoverable.value);
  recoverable.value = null;
}
function key(e: KeyboardEvent) {
  if (props.readOnly || props.locked) return;
  const input =
    e.target instanceof HTMLInputElement ||
    e.target instanceof HTMLTextAreaElement;
  if ((e.ctrlKey || e.metaKey) && e.key === "s") {
    e.preventDefault();
    save();
  }
  if (input) return;
  if ((e.ctrlKey || e.metaKey) && e.key === "z") {
    e.preventDefault();
    graph.undo();
    if (selected.value)
      selectedData.value = JSON.parse(JSON.stringify(selected.value.getData()));
  }
  if ((e.ctrlKey || e.metaKey) && e.key === "y") {
    e.preventDefault();
    graph.redo();
    if (selected.value)
      selectedData.value = JSON.parse(JSON.stringify(selected.value.getData()));
  }
  if (e.key === "Delete" && selected.value) {
    graph.removeCell(selected.value);
    selected.value = null;
    selectedData.value = null;
  }
}
onMounted(() => {
  graph = new Graph({
    container: graphHost.value!,
    width: host.value!.clientWidth,
    height: host.value!.clientHeight,
    background: { color: "var(--surface)" },
    grid: {
      // VIS-2：点阵网格（n8n/dify 画布同款 16px 规格），替代默认线网格
      type: "dot",
      size: 16,
      args: { color: "color-mix(in srgb, var(--muted, #64748b) 30%, transparent)", thickness: 1.5 },
    },
    interacting: props.readOnly ? false : undefined,
    panning: true,
    mousewheel: { enabled: true, modifiers: ["ctrl", "meta"] },
    connecting: { allowBlank: false, allowLoop: false, snap: true },
  });
  graph.use(new History({ enabled: true }));
  load();
  graph.on(
    "cell:added cell:removed cell:change:position cell:change:data edge:connected",
    () => {
      if (!loading)
        metadata.value.nodes = graph.getNodes().map((n) => n.getData());
      remember();
    },
  );
  graph.on("node:click", ({ node }) => selectNode(node));
  // 拖动与松手避让合并为一次撤销，移动节点本身不参与碰撞判断。
  graph.on("node:move", () => graph.startBatch("drag-placement"));
  graph.on("node:moved", ({ node }) => {
    try {
      const position = node.getPosition();
      const target = freePositionNear(nodeBoxes(node.id), position);
      if (target.x !== position.x || target.y !== position.y) node.setPosition(target.x, target.y);
    } finally {
      graph.stopBatch("drag-placement");
    }
  });
  observer = new ResizeObserver(() => {
    graph.resize(host.value!.clientWidth, host.value!.clientHeight);
    graph.zoomToFit({ maxScale: 1, padding: 40 });
  });
  observer.observe(host.value!);
  window.addEventListener("keydown", key);
  window.addEventListener("beforeunload", persistDraft);
});
watch(metadata, remember, { deep: true });
watch(
  () => props.definition,
  () => {
    load();
    if (props.draftKey) localStorage.removeItem("draft:" + props.draftKey);
    recoverable.value = null;
  },
);
watch(
  () => props.states,
  (states) => {
    // UIF-A2 运行态着色（对齐 n8n 语义）：节点按状态描边（等待=虚线呼吸动画），
    // 边按两端节点状态取优先级 running>error>success>waiting 染色——
    // 用户不打开任何面板即可读出整条执行链路的状态。
    const statusOf = (id: string) => states?.[id];
    const colorOf = (id: string) =>
      getComputedStyle(document.documentElement).getPropertyValue(
        "--st-" +
          (statusOf(id) === "SUCCEEDED"
            ? "ok"
            : statusOf(id) === "FAILED"
              ? "fail"
              : statusOf(id)?.startsWith("WAITING")
                ? "suspend"
                : statusOf(id) === "RUNNING"
                  ? "run"
                  : "wait"),
      );
    for (const [id, status] of Object.entries(states || {})) {
      const cell = graph?.getCellById(id);
      const running = status === "RUNNING";
      const waiting = status?.startsWith("WAITING") ?? false;
      cell?.setAttrs({
        body: {
          stroke: colorOf(id),
          strokeWidth: running ? 2.5 : 2,
          // 等待态虚线+呼吸类；运行态实线+旋转流光类；其余静止。
          strokeDasharray: waiting ? "6 4" : null,
          class: waiting
            ? "node-waiting-breath"
            : running
              ? "node-running-spin"
              : null,
        },
      });
    }
    // 边状态 = 源/目标节点状态按优先级取色；源节点成功时标输出 item 数。
    const rank = (v?: string) =>
      v === "RUNNING" ? 4 : v === "FAILED" ? 3 : v === "SUCCEEDED" ? 2 : v?.startsWith("WAITING") ? 1 : 0;
    for (const edge of graph?.getEdges() || []) {
      const sourceId = String(edge.getSourceCellId() || "").replace(/^node_/, "");
      const targetId = String(edge.getTargetCellId() || "").replace(/^node_/, "");
      const winner = [statusOf(sourceId), statusOf(targetId)].sort(
        (a, b) => rank(b) - rank(a),
      )[0];
      if (!winner) {
        edge.setAttrs({ line: { stroke: null, strokeWidth: null }, label: { text: null } });
        continue;
      }
      // 取色跟随持有胜出状态的端点；两端同状态时任取。
      const holder = statusOf(sourceId) === winner ? sourceId : targetId;
      edge.setAttrs({
        line: { stroke: colorOf(holder), strokeWidth: rank(winner) >= 2 ? 2 : 1.5 },
        label: { text: winner === "SUCCEEDED" ? itemCountLabel(sourceId) : null },
      });
    }
  },
  { deep: true },
);
// 源节点成功时，把其输出 item 数标在出边上（运行状态 nodes[].output 的行数）。
function itemCountLabel(nodeDefId: string): string | null {
  const detail = (props.runNodes || []).find(
    (n: any) => (n.nodeDefId || n.id) === nodeDefId,
  );
  const output = detail?.output;
  if (Array.isArray(output)) return output.length + " items";
  if (output && typeof output === "object") {
    const firstArray = Object.values(output).find((v) => Array.isArray(v));
    if (Array.isArray(firstArray)) return firstArray.length + " items";
  }
  return null;
}
onBeforeUnmount(() => {
  clearTimeout(draftTimer);
  // 路由切换不会触发 beforeunload；卸载前把 400ms 防抖窗口内的最后一次修改落盘。
  persistDraft();
  observer?.disconnect();
  graph?.dispose();
  window.removeEventListener("keydown", key);
  window.removeEventListener("beforeunload", persistDraft);
});
defineExpose({ focusNode, currentDraft, applyDraft: (draft:any) => load(draft.definition,draft.layout,false) });
</script>
<template>
  <!-- U09 画布 full-bleed 容器段（只包容器，不动 U06 拖拽/布局逻辑）：根容器吃满
       page-scroll 宿主高度成为 flex 列——工具行 auto、画布区 flex:1 占满剩余内容区；
       只读宿主（运行详情/调试）无确定高度时 height:100% 退化为 auto，画布区由
       tokens .canvas-layout 的 58vh 下限兜底，与原 58vh 视觉一致。 -->
  <div class="designer-root">
    <div v-if="recoverable && !readOnly" class="panel row">
      <span>发现同一修订的未提交草稿。</span
      ><el-button @click="recover">恢复未提交草稿</el-button>
    </div>
    <div v-if="!readOnly" class="row">
      <div class="actions">
        <el-dropdown @command="(cmd: string) => add(String(cmd))"
          ><el-button>添加节点 ▾</el-button
          ><template #dropdown
            ><el-dropdown-menu
              ><el-dropdown-item
                v-for="t in nodeTypes"
                :key="t.type"
                :command="t.type"
                >{{ t.label }} · {{ t.type }}</el-dropdown-item
              ></el-dropdown-menu
            ></template
          ></el-dropdown
        ><el-button @click="graph.zoomToFit({ maxScale: 1, padding: 40 })"
          >适应画布</el-button
        ><span class="muted">拖动连接桩连线 · Ctrl+S 保存 · Delete 删除</span>
      </div>
      <el-button type="primary" @click="save">保存编排</el-button>
    </div>
    <pre v-if="error" class="error" role="alert">{{ error }}</pre>
    <div v-if="issues.length" class="error" role="alert">
      <strong>请修正以下配置后再保存</strong>
      <ul>
        <li v-for="(issue, i) in issues" :key="i">
          <button
            v-if="issue.nodeId"
            class="issue-link"
            @click="focusNode(issue.nodeId)"
          >
            {{ issue.nodeId }} · {{ issue.message }}</button
          ><span v-else>{{ issue.message }}</span>
        </li>
      </ul>
    </div>
    <div class="canvas-layout" :class="{ 'overlay-panels': !readOnly }">
      <!-- U06：节点库面板——拖拽到画布落点创建，或点击添加（智能摆放）；
           U09：可编辑态浮动覆盖画布左侧（不参与文档流、不挤出滚动条，U09-02） -->
      <aside v-if="!readOnly" class="node-palette" aria-label="节点库">
        <div class="np-title">节点库</div>
        <div
          v-for="t in nodeTypes"
          :key="t.type"
          class="np-item"
          draggable="true"
          @dragstart="onPaletteDragStart($event, t.type)"
          @click="add(t.type)"
        >
          <span class="np-dot" :style="{ background: typeVisual(t.type).color }">{{ typeVisual(t.type).glyph }}</span
          ><span class="np-label">{{ t.label }}</span>
        </div>
      </aside>
      <div
        ref="host"
        class="canvas"
        @dragover.prevent
        @drop="onDrop"
      ><div ref="graphHost" /></div>
      <div class="panel properties-panel" @input.capture="emit('dirty',true)">
        <NodeProperties
          v-if="selectedData"
          ref="propertyPanel"
          :key="selectedData.id"
          :value="selectedData"
          :definition="metadata"
          :catalogs="catalogs"
          :app-code="appCode"
          :biz-category="bizCategory"
          :read-only="readOnly"
          @update="update"
          @inputs="metadata.inputs = $event"
          @outputs="metadata.outputs = $event"
        /><template v-else
          ><h2>节点属性</h2>
          <el-empty description="点击节点配置属性" :image-size="60"
        /></template>
      </div>
    </div>
  </div>
</template>
<style scoped>
/* —— U09 画布 full-bleed 容器段（方案 §7.1 高度铁律①③；只动容器样式，U06 拖拽逻辑不变）：
   根容器在编排页吃满 .page-scroll 宿主（height:100% 确定高 → flex 列），
   画布区 flex:1 占满剩余空间；min-height:auto 的内容下限由 tokens .canvas-layout
   的 58vh 下限承接（窄视口最多回退到旧 58vh 观感，不裁内容）。 —— */
.designer-root {
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.designer-root > .row,
.designer-root > .panel.row {
  flex-shrink: 0;
}
.designer-root > .canvas-layout {
  flex: 1;
}
/* —— U09-02：节点库/属性面板浮动覆盖（仅可编辑形态挂 .overlay-panels）——
   浮层绝对定位不参与文档流，画布单列吃满内容区宽；浮层自身内部滚动，
   不向页面挤出第二条滚动条。只读宿主（运行详情/调试）不挂本类，
   保持原两栏文档流（无节点库，属性面板空态跟随画布右侧）。 —— */
.canvas-layout.overlay-panels {
  grid-template-columns: minmax(0, 1fr);
}
.canvas-layout.overlay-panels .node-palette {
  position: absolute;
  inset-block: 0;
  left: 0;
  z-index: 5;
  max-height: 100%;
  box-shadow: var(--elev-2, 0 4px 12px rgba(0, 0, 0, 0.45));
}
.canvas-layout.overlay-panels .properties-panel {
  position: absolute;
  inset-block: 0;
  right: 0;
  z-index: 5;
  width: min(22rem, 45%);
  max-height: 100%;
  box-shadow: var(--elev-2, 0 4px 12px rgba(0, 0, 0, 0.45));
}
.properties-panel {
  max-height: 68vh;
  overflow: auto;
}
.issue-link {
  border: 0;
  background: transparent;
  text-decoration: underline;
  color: var(--st-fail-text);
  text-align: left;
  padding: 0.25rem;
}
.node-palette {
  align-self: stretch;
  width: 10.5rem;
  flex: none;
  overflow: auto;
  border: 1px solid var(--line, #e5e7eb);
  border-radius: 6px;
  padding: var(--sp-2);
  background: var(--surface, #fff);
}
.np-title {
  font-size: var(--text-meta, 13px);
  color: var(--muted, #64748b);
  margin-bottom: var(--sp-2);
}
.np-item {
  display: flex;
  align-items: center;
  gap: var(--sp-2);
  padding: var(--sp-1) var(--sp-2);
  margin-bottom: var(--sp-1);
  border: 1px solid var(--line, #e5e7eb);
  border-radius: 6px;
  cursor: grab;
  font-size: var(--text-meta, 13px);
  user-select: none;
}
.np-item:hover {
  border-color: var(--brand, #0ea5e9);
}
.np-dot {
  width: 1.25em;
  text-align: center;
  color: #fff;
  border-radius: 4px;
  font-size: 11px;
  line-height: 1.5;
  flex: none;
}
.np-label {
  min-width: 0;
}
.canvas-layout {
  grid-template-columns: minmax(0, 1fr) minmax(22rem, 35%);
}
/* UIF-A2：等待态虚线呼吸动画（X6 节点 body 上 class 由 states watcher 挂载）。
   stroke-dashoffset 周期位移产生"缓慢流动"观感，比 JS 动画便宜且可 disabled。 */
:deep(.node-waiting-breath) {
  animation: waiting-breath 1.6s ease-in-out infinite;
}
@keyframes waiting-breath {
  0%,
  100% {
    stroke-dashoffset: 0;
    opacity: 1;
  }
  50% {
    stroke-dashoffset: 10;
    opacity: 0.72;
  }
}
/* VIS-2：运行态 conic-gradient 旋转描边（RUNNING 专用，@property 驱动角度，
   纯 CSS 无 JS 动画循环；与呼吸动画互斥——等待用虚线呼吸，运行用旋转流光）。 */
:deep(.node-running-spin) {
  animation:
    running-spin-border 1.5s linear infinite,
    waiting-breath 1.6s ease-in-out infinite;
}
:deep(.node-running-spin) .x6-node > body,
:deep(.node-running-spin) rect {
  stroke-dasharray: none;
}
@property --spin-angle {
  syntax: "<angle>";
  initial-value: 0deg;
  inherits: false;
}
@keyframes running-spin-border {
  to {
    --spin-angle: 360deg;
  }
}
@media (prefers-reduced-motion: reduce) {
  :deep(.node-waiting-breath) {
    animation: none;
  }
}
</style>
