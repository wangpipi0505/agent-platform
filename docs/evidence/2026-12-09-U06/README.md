# U06 证据索引（画布增强——节点库拖拽面板 + 智能摆放 + 类型色与字形）

- 分支：`feat/u-batch-20261209`；代码提交：`f67f2937`（2 文件 +145/−6：`web/flow-designer/FlowDesigner.vue`、`web/flow-designer/node-metadata.ts`）+ U06-b 提交（**拖放落点就近避让补全**，2026-12-10 证据补建时对照判据发现）+ 本证据 `docs(evidence)` 提交
- **证据目录补建说明**：本卡 2026-12-09 提前交付时证据目录缺位（12 张交付卡均有 `docs/evidence/2026-12-09-*`、本卡与 U17 缺），2026-12-10 按交付规范补齐并在台账 v1.210/记录 167 登记
- 回归 stamps：`regression.txt`（与 U17 目录同一份最终 HEAD 全量：vue-tsc 0 错误、vitest **739 例 738 过 1 既有豁免**零新增；本卡 U06-b 新增 `tests/u06-placement.test.ts` 6 例全绿；两源文件自 f67f2937 后仅 U06-b 一轮改动，stamp 即本卡回归）

## 实现锚点

- 节点库面板：`FlowDesigner.vue` `<aside class="node-palette">`（十类型条目：色点+字形+`label · type`；`@dragstart` 设 dataTransfer `node-type`、`effectAllowed=copy`；画布 `@dragover.prevent`+`@drop=onDrop`；readOnly 隐藏）
- 拖放落点：`onDrop`——clientXY→`graph.clientToLocal` 画布局部坐标→16px 网格吸附；**落点撞既有节点时 `freePositionNear` 就近避让**（U06-b 补全：首版仅下拉路径有避让，判据 U06-01 第二子句「拖到既有节点上时自动就近避让」未实现）
- 智能摆放：`add()` 落点优先；下拉添加（无坐标）走 `nextFreePosition` 全局扫描（首格 80,100、步进 220×120）
- 碰撞几何纯函数层：`node-metadata.ts` `NODE_BOX`（180×48、间距 40）+ `padBoxes`（BBox 外扩）+ `hitsAny`（重叠判定，相切不算）+ `nextFreePosition` + `freePositionNear`（40px 环扫 ≤800px，兜底回全局扫描）
- 类型可辨识：`TYPE_COLORS`/`TYPE_GLYPHS`/`typeVisual`（十类型低饱和区分色+字形）+ `applyTypeVisual`/`applyAllTypeVisuals`（节点描边色+标签前缀字形，仅显示层 name/type 不变）；节点库条目与画布节点同源
- 下拉添加保底：节点类型 el-dropdown（`@command=add` → 智能摆放）
- 测试：`web/tests/u06-placement.test.ts`（6 组：padBoxes 外扩 / hitsAny 边界相切 / 全局扫描顺延 / 落点空闲原样返回 / 被占就近环扫（r=40/80 全占 → r=120 首个空闲 {280,180} 字面量锁定）/ 密铺兜底回全局扫描）

## 逐判据证据（卡面 §4 四条）

| 编号 | 证据 | 结论 |
| --- | --- | --- |
| U06-01 拖拽添加（落点即位置/遇节点避让） | onDrop 落点链 + freePositionNear 就近避让（U06-b 补全判据第二子句）；避让行为由 u06-placement 单测锁定（含「落点空闲原样返回」「被占环扫最近空闲位」） | 结构化交付 ✓；**录屏随阶段四测试补**（本机联调栈按负责人指令关闭） |
| U06-02 摆放不重叠 | 碰撞几何纯函数（外扩 40px+环扫/全局扫描）+ 单测「结果必不重叠」断言；六连加截图随阶段四 | 结构化交付 ✓；截图随阶段四 |
| U06-03 类型可辨识 | TYPE_COLORS/GLYPHS 十类型+applyTypeVisual（代码锚如上；U11 icons.ts 注册表与本色板同源声明见 U11 证据） | 结构化交付 ✓；混排截图随阶段四 |
| U06-04 回归零新增 | regression.txt（最终 HEAD 全量 739 例 738 过 1 既有豁免零新增）；flow-designer 既有自动化=`tests/flow-browser-check.js` 浏览器脚本需运行栈，随阶段四走查（布局拖动/业务不变/撤销恢复） | ✓（自动化部分） |

## 口径声明

1. 录屏/截图类判据（U06-01/02/03）随阶段四负责人测试补齐——证据以代码锚点+纯函数单测+最终 HEAD 回归 stamps 先行交付（同 U04-05「fixture 等价」签认前置声明先例）。
2. U06-b 为判据完整性补全（U06-01 第二子句），非缺陷修复；首版 f67f2937 的避让仅覆盖下拉添加路径，如实登记。
3. `flow-browser-check.js` 需运行栈，随阶段四走查执行。
