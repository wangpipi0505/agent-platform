# U05 证据索引（工作区编排体验增强——能力卡片墙 + 对话式试运行）

- 基线：分支 `feat/u-batch-20261209` @ `cdf6bff9`（实测：2026-12-09 @ cdf6bff9 后的本卡工作区；同仓 U04/U10 泳道在途文件未跟踪，归属见各判据归因说明）
- 实现锚点：
  - 卡片墙：`web/admin/src/ChatConfig.vue`（模型卡=条目下拉+能力徽标「上下文窗口/工具调用/结构化输出」`model.capability` 字典化；提示词卡=模板名+精确版本下拉（按需拉取 `/admin/prompt-templates/{code}/versions`，拉取失败回退既有数字输入）+变量列表+「预览」链接（`#/model/prompt-templates?focus=<code>` 跳 U10 模板详情锚）+当前生效版本+内联提示词文本域；技能卡墙=已发布技能网格（名称/职责摘要/最新发布版本徽标）点选即绑定+搜索框（名称/职责）+全部有权配置开关+已绑定卡（精确版本下拉默认提示「默认最新发布版 vN」/移除/查看契约 `#/skills/<code>`）；策略与安全卡收纳本体/角色/数据分类既有项；高级策略与完整配置（U07 SchemaForm）与「保存配置」入口不变）
  - 对话式试运行：`web/debug-panel/DebugPanel.vue`（默认视图=消息流：用户气泡+助手气泡（CHUNK 增量+finalAnswer 终局定格）+工具调用卡（复用 `web/webapp/src/cards/ToolCallCard.vue`，数据源=状态快照 `diagnostics.toolCalls`，即 engine.tool_call 表投影）+挂起卡（放行动作前移）+精简运行状态条；高级视图=「高级调试」折叠面板（展开才挂载）：单步/断点/技能 Mock/NamedInputs/挂起检查器/只读画布/节点状态与 LAST RUN/事件与输出（只读 CodeViewer）一个不少；数据链路完全复用 `debug-panel/events.ts` 的 streamEvents/applyEvent/executingNode 与 control/mock-rules）
  - 配套：`web/shared/dict.ts` 新增 `model.capability` 域（chat/tools/json_mode/reasoning/vision，未知值兜底原值+console.warn，U16-05 口径）；`web/webapp/src/cards/ToolCallCard.vue`+`demo-flow.ts` 增加可选 `stateLabel` 展示通道（字典化中文状态文案，缺省回退原值，色律仍按 state）
  - 测试：`web/tests/u05-config-contract.test.ts`（5 例，含改造前行编辑基线 `web/tests/fixtures/chat-config-before-u05.vue`=HEAD 提交 `cdf6bff9` 的 ChatConfig 冻结副本）、`web/tests/u05-debug-chat.test.ts`（4 例）
- 契约纪律：保存行为与载荷契约不变是硬约束——`ChatConfig.save()` 仍 `emit("save", value)`（宿主 AppWorkspacePage `saveConfig` PUT `/admin/apps/{code}/config` 不变）；调试 POST `/admin/debug-runs` 载荷同构（appCode/mode/inputs/breakpoints/mocks）

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U05-01 基准步数 ≤8 | 演示复现路径见 `U05-01-步数清单.md`（build:mock+preview，逐动作计步） | `U05-01-步数清单.md` + `U05-01/step0..step45-*.png`（5 张逐动作截图） | **实测 6 步 ≤8**：点技能卡绑定(1)+点模板下拉(2)+点模板选项(3)+点「调试」锚点(4)+输入试运行内容(5)+点「运行」(6)；全程不离开「对话配置」「调试」两分区。录屏以逐动作截图序列替代（执行环境无录屏能力，步骤可人工复现） |
| U05-02 契约一致 | `cd web && npx vitest run tests/u05-config-contract.test.ts` | `U05-02-契约对比测试.txt` | 5/5 通过。改造前 ChatConfig（fixture=HEAD 冻结副本）与卡片墙在**同一份目录桩**上按同一组用户意图逐控件驱动（绑技能+精确版本、换模板+精确版本、换模型、改内联提示词），保存载荷 `toEqual` 全等：`{code,version}` 同形、sha256 同步清除、透传键（temperature/maxTurns/knowledgeBases/welcome/ontology/guard/requiredLabels/promptSource）逐字段保留；空配置起步的初始化脚手架与普通模式添加模板行同载荷 |
| U05-03 试运行事件一致 | `cd web && npx vitest run tests/u05-debug-chat.test.ts` | `U05-03-04-事件一致与走查.txt` | 4/4 通过。同一 SSE 帧流：对话式视图消费路径与旧调试视图状态机（applyEvent 累积）类型序列全等 `[NODE_STARTED,NODE_FINISHED,NODE_STARTED,TOOL_CALL_FINISHED,RUN_FINISHED]`，终局后与权威快照事件面一致（restore 覆盖=旧视图同行为）；工具调用卡视图与 `diagnostics.toolCalls`（engine.tool_call 投影）逐行一致（skillCode/args/result/status+字典化状态文案「成功」）；运行载荷 `{appCode,mode,inputs,breakpoints,mocks}` 与旧视图 start() 同构 |
| U05-04 高级能力无回归 | 同上文件第 4 例（源码走查）+ `U05-04/高级调试展开-*.png`；既有 debug 测试 `cd web && npx vitest run tests/control.test.ts tests/chunk.test.ts tests/stream.test.ts tests/expiry.test.ts tests/core.test.ts` | `U05-04-高级走查与既有debug测试.txt` | 高级调试折叠内单步(单步 radio)/断点(断点节点 aria)/技能 Mock(添加技能 Mock)/NamedInputs/挂起检查器(查看完整请求/查看变量)/事件输出(只读 CodeViewer)/只读画布/节点状态与 LAST RUN/控制版本载入保存/重新连接观察/放行动作（执行本节点/运行到断点/运行到结束）/终止——22 个锚点走查全过；演示截图确认展开可用；既有 debug 域测试全绿 |
| U05-05 回归零新增失败 | `cd web && npx vitest run`；`cd web && npx vue-tsc --noEmit`；四个 `--config tests/*.config.ts` 定向 | `U05-05-回归报告.txt` | vitest **698 passed / 2 failed（700 总数）**，对照基线 674/675：本卡新增 9 例全过、既有测试零新增失败；2 个失败均非本卡——`semantic-product-mounts`（既有环境性失败，基线同败，豁免）+ `quick-build-wizard`（U04 泳道在途未跟踪测试，本卡工作期间新出现）；vue-tsc 本卡改动文件 **0 错误**（唯一报错 `quick-build-wizard.test.ts` TS2339 归属 U04 在途文件）；四个 .check 定向配置与 U07 基线一致（planning-ui 1 过 1 败=对话页 DOMPurify node 环境既有失败，**ChatConfig 本体保存用例通过**；其余 4/4、13/13、2/2 全绿） |

## 回归报告

- `U05-05-回归报告.txt`：全量 vitest、vue-tsc、planning-ui/configuration-pages/onboarding-session/app-chat-tools 四个定向 .check 配置输出（含失败归因说明）。
- 本卡改动文件：`web/admin/src/ChatConfig.vue`、`web/debug-panel/DebugPanel.vue`、`web/shared/dict.ts`、`web/webapp/src/cards/ToolCallCard.vue`、`web/webapp/src/demo-flow.ts`、`web/tsconfig.json`（仅追加 `tests/fixtures` 排除，冻结基线副本不参与 vue-tsc）、`web/tests/u05-config-contract.test.ts`、`web/tests/u05-debug-chat.test.ts`、`web/tests/fixtures/chat-config-before-u05.vue`。

## 遗留与豁免声明

1. **演示环境工具调用卡不可达（非本卡缺陷）**：mock 传输层的调试运行状态快照不带 `diagnostics.toolCalls`（`web/shared/mock-transport.ts` 为 U04 泳道在途文件，本卡不改），演示里试运行消息流呈现用户/助手气泡与状态条；工具调用卡取数链路（engine.tool_call 投影 → ToolCallCard）由 U05-03 组件级证据锁定，真实引擎下同一链路自动呈现。如需演示可见，可另开卡在 mock 调试快照补 diagnostics。
2. **录屏以逐动作截图替代**：执行环境无屏幕录制；`U05-01/` 内 5 张截图与计步清单一一对应，步骤可按清单人工复现录屏。
3. **「对话」分区锚点名**：CHAT 应用宿主侧锚点标签为「编排」（key=orchestration/chat，卡面口径「分区骨架不动」），卡片墙即该分区内容；FLOW 应用的「对话配置」锚点同挂本组件。
4. **技能卡墙「全部有权配置」开关**：沿用原 SkillReferencePicker 的分类过滤语义（默认按应用业务分类过滤，勾选后显示全部有权配置技能）；绑定即写 `{code}`（版本不显式固定，保存时由服务端按最新发布版固定），显式选择版本则写 `{code,version}`——与行编辑逐字段一致（U05-02 第 1 例覆盖两种路径）。
5. **同仓在途泳道**：U04（quick-build）与 U10（PromptTemplatesPage/resources）文件未跟踪/在途，其失败与类型错误不归属本卡；U05 提示词卡「预览」链接指向 U10 交付的 `#/model/prompt-templates?focus=<code>` 直达锚（U10 未合入时退化为打开模板列表页，不影响本卡功能）。
