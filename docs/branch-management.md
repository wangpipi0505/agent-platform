# 构建平台分支与发布基线

## 当前主线

算法重组工具的智能体构建平台使用 `main` 作为本地主线。编写或验证新功能前，在本工程的工作树运行 `git status -sb` 确认分支。当前主工作树是 `代码/_worktrees/upgrade-20261103/agent-platform`，已切换到 `main`。

2026 年 12 月 14 日以已部署到 E2 的 `platform-e2-20261214-r1` 为基线。整理时合入了两条仅包含验收资料的历史分支，共 57 个文件。以发布标签为参照校验，源码、契约、依赖和部署脚本逐文件一致。[E2 正式切换记录](evidence/E2-20261211/platform-upgrade.md)

## 分支去向

| 整理前的本地分支 | 提交 | 用途 | 去向 | 归档标签 |
| --- | --- | --- | --- | --- |
| `feat/u-batch-20261209` | `c6b1a319` | E2 平台收尾、正式上线和旧版停服 | 已纳入主线 | `archive/platform-20261214/e2-platform-release` |
| `upgrade/20261103` | `6e711e23` | 平台升级起点与联调脚本 | 已纳入主线 | `archive/platform-20261214/platform-upgrade-foundation` |
| `wip/r37-20261209-snapshot` | `94c2f445` | 易用性批次之前的开发现场快照 | 仅归档 | `archive/platform-20261214/workspace-snapshot-before-usability` |
| `feat/v1.2-implementation` | `29fa9af9` | 旧版工具定义冻结、工具对话准入和 FLOW 配置 | 在用工作树，待独立移植 | `archive/platform-20261214/legacy-tool-binding-and-flow` |
| `feat/ap2-admission` | `c5a0c191` | 旧版工具对话准入，提交已包含在旧版工具绑定分支 | 锁定工作树，沿旧版分支统一处理 | `archive/platform-20261214/legacy-tool-chat-admission` |
| `r37-evaluation-delegation` | `c4eab377` | 委派评测与工作台业务链验证 | 已纳入主线 | `archive/platform-20261214/evaluation-delegation` |
| `evidence/r48-20261127-failure` | `9f5fced6` | E2 模型故障与最终状态验收 | 资料已合入主线 | `archive/platform-20261214/e2-model-failure-evidence` |
| `evidence/r22-20261127-plan4` | `471f0f75` | E2 门户计划入口验收与冻结记录 | 资料已合入主线 | `archive/platform-20261214/e2-portal-plan-evidence` |
| `evidence/e2-20261127-frozen` | `62ae05af` | E2 冻结候选版本和联调回执 | 已纳入主线 | `archive/platform-20261214/e2-frozen-candidate-evidence` |
| `r39-platform-role-storage` | `5f759e74` | 平台角色存储与应用授权 | 已纳入主线 | `archive/platform-20261214/platform-role-access` |
| `r41-subject-lookup-fail-closed` | `c7deaaf6` | 门户主体信息缺失时拒绝换票 | 已纳入主线 | `archive/platform-20261214/portal-subject-deny-by-default` |
| `r38-user-mgmt-subject-lookup` | `73b6c0e8` | 门户换票时查验用户状态 | 已纳入主线 | `archive/platform-20261214/user-directory-subject-lookup` |
| `r36-agent-task-execution` | `9868df0b` | 单步 Agent 任务执行及终态 | 已纳入主线 | `archive/platform-20261214/agent-task-execution` |
| `r35-portal-runtime-ingress` | `392ac0f4` | 门户会话、任务和记忆入口 | 已纳入主线 | `archive/platform-20261214/portal-runtime-ingress` |
| `r32-r33` | `15c9214c` | 提示词来源与运行授权校验 | 已纳入主线 | `archive/platform-20261214/prompt-source-and-run-authority` |
| `r34-gateway-v1` | `934e1476` | 网关用户面 v1 路由 | 已纳入主线 | `archive/platform-20261214/gateway-v1-portal-route` |
| `r26-test-tickets` | `49c6c94f` | IAM 票据契约与 E2 验收记录 | 已纳入主线 | `archive/platform-20261214/iam-ticket-evidence` |
| `phase0/baseline-freeze` | `381f0aaa` | 升级前契约和本体裁剪基线 | 已纳入主线 | `archive/platform-20261214/design-contract-freeze` |
| `legacy/baseline-20261113` | `9eb23b2e` | 旧工作树阶段零快照 | 已纳入主线 | `archive/platform-20261214/initial-upgrade-snapshot` |

上表 19 个旧分支尖端均有带说明的附注标签。两条既有工作树正在使用的分支继续保留，其他 17 条本地分支已收起。可用 `git tag -n1 --list 'archive/platform-20261214/*'` 查看归档说明。

`feat/v1.2-implementation` 和 `feat/ap2-admission` 都有实际代码差异，后者的提交已包含在前者。旧版使用应用 `V111` 和引擎 `V226`，当前主线的同号迁移已经用于其他结构。合并试算分别有 7 处和 4 处路径冲突。工作快照有 16 处冲突。后续需要某项旧能力时，从 `main` 建立专题分支，逐项验证被移植的行为、Flyway 历史和存量 E2 数据。

公开 GitHub `origin` 仍有 7 个远端分支，默认分支仍是 `feat/v1.2-implementation`。本次整理范围是本地仓库。GitHub CLI 未登录。

## 后续开发

- `main` 保持可发布，从 `main` 创建 `feature/<功能>`、`fix/<问题>` 或 `docs/<文档主题>`，例如 `fix/skill-timeout`。分支的目的、验收依据和关联问题写在提交或合并请求说明中。
- 本地分支可用 `git branch --edit-description <分支>` 添加用途说明。仓库内面向团队的分支决策写在这篇文档或相应的合并记录中。
- 部署后用 `platform-<环境>-<年月日>-r<序号>` 标记实际发布提交。需要查阅或恢复历史时，先用 `git show <归档标签>` 看说明，再用 `git branch <恢复分支名> <归档标签>` 建立恢复分支。
