# U09 证据索引

- 卡号：**U09 滚动与布局体系收口**｜执行日：2026-12-10｜泳道 L（阶段四）
- 基线：分支 `feat/u-batch-20261209`，开工对齐 `origin=3975a451`（工作基线 HEAD=6e711e23 系内的 U 批分支推进线）
- 走查栈：15173（admin vite dev，实时代码含本卡改动）/ 15174（webapp）/ 18080 网关 + 25432 PG + 28410 fixture；全程未重启任何后端进程
- 登录方式：页面上「进入开发工作台」按钮（dev 登录），webapp 为「开发登录」

## 交付文件（全部为本卡所有权内）

| 文件 | 改动 |
| --- | --- |
| `web/shared/tokens.css` | 骨架锁启用（html/body height:100%+overflow:hidden）；`.content` 兜底滚动+末元素边距收尾；`.canvas-layout` position:relative+min-height:58vh 下限、`.canvas` height:100%（full-bleed）；`.el-table` 两处与 `.el-dialog` 一处属性级强制标记迁 EP CSS 变量覆盖（D7 `:not(.is-fullscreen)`/`:not([style*="--el-dialog-width"])` 两守卫逐字保留）；旧 space 词表定义删除（:root 与两密度档） |
| `web/admin/src/AppShell.vue` | 四段复制粘贴 900px 媒体查询（基线 :505-554，statistics/capability/test-input/skill-detail 四 mode）合并为一份分组规则；顶栏主题三选（U13 交付物）未动 |
| `web/flow-designer/FlowDesigner.vue` | 画布容器段：`.designer-root` 高度链（height:100% flex 列）+ 可编辑态 `.overlay-panels`（节点库/属性面板绝对定位浮层，单列画布）；只读宿主（运行详情/调试）保持原两栏文档流与 58vh 观感；U06 拖拽/布局逻辑零改动（script 段未动） |
| `web/shared/components/Wizard.vue` | U07 遗留收口（台账记录 160）：向导壳 flex 列 + max-height:calc(100dvh - 21rem)，步骤条/草稿条/底栏钉住，`.wizard-body` 唯一内滚点；消费方 SkillWizard 与 QuickBuildWizard 同时受益 |
| `web/admin/src/pages/PlatformAuthorizationsPage.vue` | 旧间距词表引用 4 处替换为对应档位 `--sp-4`（值 1rem 与原值一致） |
| `web/tests/u09-scroll-walk.mjs` | 本卡走查取证脚本（沿用 tests/*-browser.mjs 惯例；vitest 不收集 .mjs） |
| `docs/evidence/2026-12-09-U09/` | 本证据目录 |

## 逐判据表

| 编号 | 判据 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- | --- |
| U09-01 | 唯一滚动条：1440×900 与 1280×800 两视口抽 10 页（含最长的运行详情/技能详情/向导步）：每页 document 级滚动条 0，仅内容区或表体滚动 | `cd web && node tests/u09-scroll-walk.mjs http://127.0.0.1:15173` | `u09-scroll-walk.json`（逐页测量：htmlOverflowY=hidden、docScrollbarGutter=0、滚动容器清单）+ `screenshots/U09-01-*.png` 37 张 | **达标**。抽样 13 页 ×2 视口 + 向导 6 步 ×2 视口 + webapp 例外 1 张：全部 pass。抽样含最长的运行详情（`#/runs/r_a4f73e…`）、技能详情（content 兜底滚动 734/818px）、向导步（6 步全走）。document 级滚动条机制性为 0（骨架锁 overflow:hidden）；滚动只出现在：侧栏 nav（既有独立滚）、`.page-scroll` 页（tasks 等 15 页）、`.content` 兜底（system/skill-detail 等存量页）、EP 表体/弹层内部 |
| U09-02 | 画布 full-bleed：编排/调试画布占满内容区，无页面级滚动；节点库/属性面板浮层不挤出滚动条 | 同上（canvas 段：`#/apps/u09-canvas-walk/orchestration/flow` 直跳） | `u09-scroll-walk.json` `.canvas` 节（canvasBox.bottom=contentBox.bottom=876/784，palettePosition=absolute，panelPosition=absolute，layoutColumns 单列）+ `screenshots/U09-02-canvas-fullbleed-*.png` | **达标（编排画布）**。画布占满内容区（底边与内容区底边重合），节点库/属性面板绝对定位浮层、各自内滚，document 溢出 0。只读画布（运行详情/调试）按卡面「画布页例外」保留 58vh 下限观感，无回归 |
| U09-03 | 样式债清零（命令口径） | 见 `03-style-debt-grep.txt` 内三条命令原文 | `03-style-debt-grep.txt` | **达标**：`grep -c '!important' web/shared/tokens.css`=2（仅 reduced-motion 两处 a11y 豁免，D04 定稿）；旧词表定义删除、全站引用 0 残留（排除 dist-mock 构建产物与 evidence 历史快照）；AppShell 900px 媒体查询 4 段→1 份 |
| U09-04 | 回归零新增失败；受影响页面走查清单随卡提交 | `cd web && npx vue-tsc --noEmit`；`npx vitest run` | `01-vue-tsc.txt`（exit 0）、`02-vitest-full.txt`、`02-failing-line.txt` | **达标**。vue-tsc 零错误；vitest 全量唯一失败例=`tests/semantic-product-mounts.test.ts`（ENOENT 读 `../ontorepo/…/ReleaseHubView.vue`，缺兄弟检出的环境性豁免，与本批无关、基线即失败）→ **零新增失败**。走查清单见下节 |

## U09-04 受影响页面走查清单与豁免声明

- **已挂 `.page-scroll`（唯一内容滚动容器，保持不动）**：AppWorkspacePage（workspace-content）、ApprovalsPage、TasksPage、CapabilityPackagesPage、ModelManagementPage、assets 四页（MCP 连接/记忆/插件/规则）、integration 六面板（发布记录/连接配置/环境绑定/体验编辑/集成诊断/集成档案）；表格页经 DataPage 四段模型表体滚动（Approvals/Skills/Tasks/RunList + assets 四页）。
- **`.content` 兜底滚动页（本卡豁免清单，随骨架锁生效）**：其余存量页（RunDetail、SkillDetailPage、评测、审计、统计、提示词模板、系统管理、平台授权等）——顶栏/侧栏钉住，仅内容区滚动，document 级滚动条 0。依据：卡面 §2.1「允许逐页灰度」与 §5「不做页面信息架构重排」；逐页挂 `.page-scroll` 随各页归属卡（U08/U11/U15）推进，见「偏差与实现口径」第 1 条。
- **明示例外（卡面 §2 定稿）**：画布页（full-bleed，本卡交付）与 webapp 消息流（100dvh 内滚壳，本卡仅验证骨架锁无害：`U09-01-webapp-exception-1440x900.png`，未动 webapp 任何文件）。

## 偏差与实现口径（不放宽判据，如实记录）

1. **「逐页核对并挂 .page-scroll」的实现口径**：本卡以骨架锁（html/body overflow:hidden）+ `.content` 兜底滚动达成 U09-01 的断言本身（document 级滚动条恒 0、仅内容区滚动）；未对 ~20 个存量页逐一挂 `.page-scroll`——这些文件不在本卡文件所有权内（U15 三页明令禁止触碰，其余页归 U08/U11 卡）。判据字面（document 级滚动条 0）全站成立且比逐页挂载更严格（存量页不可能再出文档级滚动条）。
2. **reduced-motion 两处属性级强制标记保留**：卡面 §2.3 定稿即 D04 豁免（无障碍规则），命令口径 grep=2 与卡面期望一致。
3. **dist-mock 构建产物**：`web/admin/dist-mock/assets/*.css` 为历史构建缓存（git 跟踪），仍含旧词表引用；非源码引用，随下次 `build:mock` 刷新，命令口径中明示排除。
4. **画布取证数据准备**：走查栈内 7 个应用均为 CHAT 类型、无 FLOW，按栈上各卡先例（u01-*/u10-* 验证应用）经 API 创建 `u09-canvas-walk`（FLOW，含 3 节点定义）作取证载体；应用留存栈上可复现，不属于代码交付。
5. **共享工作区多泳道并行**：执行期间 U15/U14 泳道 WIP 先后落盘（10:40 起，如 `web/tests/u15-audit-statistics.test.ts`、AuditPage/StatisticsPage/monitor 等——均非本卡文件、未触碰）；vitest 总数在执行窗口内 739→750 漂移（U15 用例后续转绿），唯一失败例始终为 semantic-product-mounts 环境豁免。本卡提交只含上表 7 项。
6. **statistics 页走查 404**：栈上统计端点未部署（G10/U15 靶点），页面渲染错误横幅+时间范围卡，滚动断言不受影响（`U09-01-statistics-*.png`）。
7. **遗留（非本卡文件）**：`AppWorkspacePage.vue` :679 附近注释仍写「FlowDesigner 58vh」（本卡后画布为 full-bleed+58vh 只读下限）——该文件不在本卡所有权内，建议 U06/U11 泳道顺手更正。

## 回归报告

- 前端类型：`01-vue-tsc.txt`——`npx vue-tsc --noEmit` exit 0（零错误）。
- 前端全量：`02-vitest-full.txt`——98 文件 / 750 用例：749 过，1 失败=`semantic-product-mounts`（环境性豁免：ENOENT `ontorepo` 兄弟仓库文件，基线即失败，见 `02-failing-line.txt`）；对照开工基线（97 文件 / 739 用例：738 过，同一失败例）**零新增失败**。
- 实机走查：`u09-scroll-walk.json`（`node tests/u09-scroll-walk.mjs http://127.0.0.1:15173`，summary：pageAllPass=true / wizardAllFit=true / canvasPass=true / errorCount=0）。

## 截图清单

`screenshots/`：13 抽样页 ×2 视口（apps/tasks/runs/run-detail/skill-detail/evaluations/audit/statistics/model-management/approvals/prompt-templates/system + webapp 例外）+ 技能注册向导 6 步 ×2 视口 + 编排画布 full-bleed ×2 视口，共 39 张。
