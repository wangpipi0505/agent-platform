# U16 证据索引（全站中文显示规范——枚举字典化）

- 基线：分支 `feat/u-batch-20261209` @ `6e711e23`（实测 2026-12-09，工作区 clean 起步）
- 实现唯一映射点：`web/shared/dict.ts`（33 域 240 项，含错误码处置文案 32 条）；字典初版清单见同目录 `dict-初始清单.md`

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U16-01 表格零英文 | 逐页目检五页状态/类型/模式列（RunList/TasksPage/SkillsPage/EvaluationReport/AuditPage）；源级锚点：五页状态列均经 `StatusTag`/`dictValue`/dict 委托的 `statusLabel` | 本 README「五页接入面」节 | 状态列（运行 11 态/任务 13 态管道/技能/评测/审计事件 12 类）、类型列（对话/流程、工具/引导、事件类型）全部中文标签；标识符（runId/digest/编码）保留等宽原文 |
| U16-02 下拉零英文 | 目检五页筛选/表单下拉；选项集合锚点：`grep -n "dictOptions(" web/admin/src` | 本 README「下拉=字典键集合生成」节 | RunList 状态筛选、SkillsPage 状态筛选（文本输入升级为字典选项下拉）、AuditPage 事件类型筛选（同）、TasksPage 13 态管道 chips、ChatConfig 角色/数据分类下拉选项全部中文且由 `dictOptions`/dict 标签生成 |
| U16-03 字典单源 | `grep -rn "row.status\|\.status }}" web/admin/src web/webapp/src`（排除 node_modules） | `U16-03-grep-baseline-before.txt`（79 命中）、`U16-03-grep-after.txt`（64 命中） | 79→64：25 处经 dict/StatusTag/收编后 statusLabel 直接包装；26 处为逻辑比较/解析层取值（非显示绑定）；其余 13 处为多行换行延续（实际包装在下一行）或既有中文三元（启用/停用、已发布/仅草稿等，输出已中文）。**显示面无英文枚举直出残留**；唯一映射点=`shared/dict.ts`（resource-format.statusLabel/reason-code-text/AppChatPanel.statusText 等散落映射全部收编委托） |
| U16-04 错误呈现 | ChatConfig 触发保存契约错误（完整配置 JSON 解析失败/配置加载失败）；源锚点 `data-test="chat-config-error"`、`error-code-detail` | `web/admin/src/ChatConfig.vue`（error-collapse + details 折叠） | 主文案=中文处置建议（`dictErrorSummary`：已知码取 `errcode.*` 文案）；错误码/原始报文收进"详情"折叠；表单提示里的 SYS-EGRESS-4031 同样移入折叠、主句改为中文描述 |
| U16-05 漏配兜底+回归 | `cd web && npx vitest run`（`tests/dict.test.ts` 六用例：未知键兜底原值+console.warn、中性灰样式锚点、13 态管道选项） | `U16-05-vitest-final.log` | 656 passed / 1 failed——唯一失败为基线既有环境性失败（`semantic-product-mounts.test.ts` ENOENT 外部 ontorepo 路径，6e711e23 基线同败，按规范 stash 对照口径豁免）；**对照基线零新增失败**（基线 650 passed/1 failed → 656 passed/1 failed，净增 6 条 dict 用例全绿） |
| 回归·类型 | `cd web && npx vue-tsc --noEmit` | `vue-tsc-final.log` | 0 error（exit 0） |

## 五页接入面（截图级描述）

1. **运行列表 RunList**：状态列=`StatusTag`（6px 色点+中文，RUNNING 脉冲）；状态筛选下拉=「排队中/运行中/等待确认/等待外部/成功/失败/已取消…」（字典选项）；「用途」列 trigger 域中文（对话/任务/调试/评测）；筛选 chip 回显状态中文名。
2. **任务工作台 TasksPage**：13 态管道 chips 全中文（已受理→排队→运行→规划中→计划就绪→等待确认→等待外部→等待上游→等待对账→待补参→成功→失败→已取消）；任务卡头状态=`StatusTag`；模式字段=规划/执行；任务树步骤/子任务状态中文；未决调用「核对：已收到回执/未收到回执/核对未知」；矩阵按钮文案经 `task.action` 域。
3. **技能库 SkillsPage**：状态列=`StatusTag`（草稿/已发布/已停用/已归档…）；状态筛选由文本输入改为字典选项下拉；类型列=引导 tag / HTTP 接口、MCP 工具；kind chips 计数中文；访问范围列=私有/业务系统/角色可见/公开；筛选 chips 回显中文。
4. **评测报告 EvaluationReport**：用例结果（通过/输出不符/执行出错/等待人工确认…）、报告状态、归因行（应用侧失败/依赖侧失败/无归因）全部经 dict；断言七模式标签在 `report.assertion` 域随卡登记。
5. **审计 AuditPage**：事件列=运行启动/运行结束/审批已记录/模型派发失败/集成路径被拒…（原码保留在 title 悬浮）；事件类型筛选下拉=字典 12 项。

## 下拉=字典键集合生成

`grep -n "dictOptions(" web/admin/src` 命中：RunList.vue（run.status）、TasksPage.vue（task.state）、SkillsPage.vue（skill.status）、AuditPage.vue（audit.type）。

## 遗留与豁免声明

- 基线既有环境性失败豁免：`tests/semantic-product-mounts.test.ts` 读取本 worktree 外的 `../ontorepo/web/apps/onto-admin/src/views/ReleaseHubView.vue`（ENOENT），6e711e23 基线即败，与本卡改动无关。
- 输出已中文的散落三元（PluginsPage 启用/停用、RulesPage 已发布/仅草稿、McpConnectionsPage 连通态、PlatformAuthorizationsPage 有效/已回收、OperationsPage alertStatusLabel）保留原实现，建议后续卡统一收编 dict（本次未动，避免扩大改动面）。
- `web/admin/src/pages/integration/integration-console.ts` 的 `status: text(row.status)` 为解析层字段归一（非显示绑定），显示点已在面板模板经 dict 包装。
- 工作区内 monitor/*.java、scripts/dev-fixture-model.mjs、V243 迁移为同工作区其他泳道改动，未纳入本卡提交。
