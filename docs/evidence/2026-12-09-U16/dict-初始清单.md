# U16 字典初始清单（全站现存枚举盘点）

- 卡号：**U16**｜实测：2026-12-09 @ 6e711e23（feat/u-batch-20261209）｜唯一权威实现：`web/shared/dict.ts`
- 口径：键=`域.枚举值`（值=接口原始枚举，只动显示层不改载荷）；`dict()`/`dictValue()` 取中文标签（可附 title 一句话说明）；`dictOptions("域")` 由字典键集合生成下拉选项；漏配兜底显示原值 + `console.warn("dict missing: 域.值")`。
- 总量：**33 域 240 项**（状态类 12 域 106 项、类型/模式类 12 域 62 项、角色/标签/动作等 9 域 72 项中含错误码处置文案 32 条）。
- 登记纪律（编码与交付规范 §2.4）：**新增枚举必须先在本清单登记（并同步 dict.ts）再使用**；后续新枚举随卡登记追加。

## 1 状态域（12 域 106 项）

| 域 | 值集 | 中文标签要点 | 消费点 |
| --- | --- | --- | --- |
| `run.status`（11） | PENDING/QUEUED/RUNNING/WAITING_APPROVAL/WAITING_EXTERNAL/WAITING_STEP/SUCCEEDED/FAILED/CANCELLED/ERROR/DISABLED | 待运行/排队中/运行中/等待确认/等待外部/等待单步放行/成功/失败/已取消/执行出错/已停用 | RunList 状态列+下拉、RunDetail、ResourceDetail 受控测试、SessionDetailPage 调用状态、AppChatPanel 工具调用链 |
| `task.state`（13） | ACCEPTED/QUEUED/RUNNING/PLANNING/PLAN_READY/WAITING_APPROVAL/WAITING_EXTERNAL/WAITING_DEPENDENCIES/WAITING_RECONCILIATION/NEEDS_INPUT/SUCCEEDED/FAILED/CANCELLED | 已受理/排队/运行/规划中/计划就绪/等待确认/等待外部/等待上游/等待对账/待补参/成功/失败/已取消（task-states 契约 13 态管道） | TasksPage 管道 chips+任务卡 StatusTag+任务树步骤/子任务 |
| `report.status`（13） | PENDING/CREATED/READY/RUNNING/WAITING_EXTERNAL/WAITING_APPROVAL/WAITING_STEP/SUCCEEDED/FAILED/CANCELLED/ERROR/ACCEPTED/REJECTED | 排队中/已创建/准备中/运行中/等待外部任务/等待人工确认/等待单步放行/执行成功/执行失败/已取消/执行出错/评测已通过/评测未通过 | EvaluationReport 用例结果 |
| `report.result`（3） | PASS/OUTPUT_MISMATCH/ERROR | 通过/输出不符/执行出错 | EvaluationReport 单用例结论 |
| `skill.status`（9） | DRAFT/PUBLISHED/DISABLED/ARCHIVED/DEPRECATED/SUPERSEDED/ACTIVE/ENABLED/PENDING | 草稿/已发布/已停用/已归档/已废弃/已替代/启用/启用/待处理 | SkillsPage 状态列+下拉、ResourceDetail 版本标签、OnboardingSessionWorkspace 导入草稿 |
| `app.status`（6） | DRAFT/PUBLISHED/DISABLED/ARCHIVED/DEPRECATED/SUPERSEDED | 草稿/已发布/已停用/已归档/已废弃/已替代 | CapabilityPackagesPage 应用列表、resource-format 收编前的应用面 |
| `resource.status`（18） | DRAFT/PUBLISHED/DISABLED/ARCHIVED/DEPRECATED/SUPERSEDED/ACTIVE/ENABLED/QUEUED/RUNNING/WAITING_APPROVAL/WAITING_EXTERNAL/SUCCEEDED/FAILED/CANCELLED/PENDING/ACCEPTED/REJECTED | 资源中性表述（原 `resource-format.statusLabels` 散落映射整体收编，语义不变） | 全资源列表（apps/skills/providers/entries/templates/evaluations/memories）经 `statusLabel()` 委托 dict |
| `node.status`（10） | 同 run.status 词表 | 节点粒度状态 | RunDetail 节点表/树形时间线 |
| `approval.status`（5） | PENDING/APPROVED/REJECTED/EXPIRED/CANCELLED | 待审批/已批准/已拒绝/已过期/已取消 | AppChatPanel 审批卡、授权审批面 |
| `release.status`（5） | ACTIVE/APPROVED/PENDING/DISABLED/ARCHIVED | 已生效/已批准/待生效/已停用/已归档 | ConfigReleasesPanel、integration-console 诊断明细 |
| `integration.status`（6） | APPROVED/ACTIVE/DISABLED/DRAFT/PENDING/REJECTED | 已批准/已生效/已停用/草稿/待审批/已拒绝 | 连接档案/环境绑定/集成配置/体验编辑/受控连接检查 |
| `onboarding.session.status`（5）+`step.status`（5） | DRAFT/RUNNING/PUBLISHED/CANCELLED/FAILED；PENDING/RUNNING/SUCCEEDED/FAILED/CANCELLED | 草稿/进行中/已发布/已取消/失败；待处理/运行中/成功/失败/已取消 | OnboardingSessionWorkspace 会话列表/步骤回执 |

## 2 类型/模式域（12 域 62 项）

| 域 | 值集 | 中文标签要点 | 消费点 |
| --- | --- | --- | --- |
| `app.type`（2） | CHAT/FLOW | 对话/流程 | CapabilityPackagesPage |
| `skill.kind`（2）+`skill.type`（3） | TOOL/GUIDE；HTTP/MCP/TOOL | 工具/引导；HTTP 接口/MCP 工具/工具 | SkillsPage 类型列+分型 chips、分型 tag |
| `node.type`（10） | START/END/LLM/SKILL/CONDITION/CODE/RETRIEVE/CONFIRM/AGENT/ONTOLOGY | 开始/结束/模型/技能/条件/代码/检索/确认/代理/本体（AppPublicationService.typeChecks 白名单十类） | RunDetail 节点类型列 |
| `report.assertion`（7） | EXACT/JSON_SUBSET/TEXT_EQUALS/CONTAINS/REGEX/SCHEMA/NUMERIC_TOLERANCE | 严格相等/JSON 子集/文本相等/包含片段/正则匹配/Schema 校验/数值容差（断言七模式，语义与 shared/assertion.ts MODE_META 同源） | 评测断言面 |
| `report.attribution`（3） | NONE/CONVERSATION_FAILURE/DEPENDENCY_FAILURE | 无归因/应用侧失败/依赖侧失败（归因三值，monitor/EvaluationService） | EvaluationReport 归因行 |
| `audit.type`（12） | RUN_STARTED/RUN_FINISHED/APPROVAL_RECORDED/APPROVAL_DONE/CANCEL_IN_FLIGHT/PROCESS_CANCEL_RECEIPT/MODEL_DISPATCHED/MODEL_DISPATCH_FAILED/MODEL_OUTPUT_VALIDATED/NODE_FAILED/INTEGRATION_PATH_FORBIDDEN/INTEGRATION_TASK_CANCEL | 运行启动/运行结束/审批已记录/审批完成/取消进行中/取消回执/模型已派发/模型派发失败/模型输出已校验/节点失败/集成路径被拒/集成任务取消（engine.run_event.type + 集成票据审计投影） | AuditPage 事件列+筛选下拉 |
| `task.mode`（4） | PLAN/AGENT/Plan/Agent | 规划/执行 | TasksPage 任务卡模式 |
| `task.action`（11） | VIEW_DEPENDENCIES/CANCEL/GOTO_CONFIRM/VIEW_EXTERNAL/TRACK_EXTERNAL/ADOPT_EXTERNAL/RETRY/DISCLOSE/RESUME/REISSUE/EXPORT | 查看依赖链/取消/去确认/查看外部引用/查证外部任务/采纳外部结果/重发调用/披露待对账/恢复/重新发起/导出结果（availableActions 矩阵文案；漏配动作不渲染） | TasksPage 动作行 |
| `trigger`（7） | CHAT/TASK/DEBUG/EVALUATION/MANUAL/DEMO/PORTAL | 对话/任务/调试/评测/手动/演示/门户（engine.run.trigger_type） | RunList「用途」列 |
| `template.kind`（3） | QUERY/FILE_ANALYSIS/CONTROLLED_WRITE | 查询/文件分析/受控写入（OnboardingTemplate.KINDS） | OnboardingTemplatesPage 种系列 |
| `diag.status`（4） | OK/WARN/BLOCKED/UNKNOWN | 正常/有警告/被阻断/未知（integration-console diagnoseStages） | IntegrationDiagnosticsPanel |
| `plan.status`（10）+`plan.stage`（5） | SUCCEEDED/RUNNING/PLANNING/PENDING/WAITING_APPROVAL/NEEDS_INPUT/NO_WINDOW/BLOCKED/REJECTED/CANCELLED；SUBMITTED/RUNNING/SUCCEEDED/FAILED/CANCELLED | 已完成/进行中/规划中/待处理/等待人工确认/需要补充信息/没有可用窗口/约束不满足/已拒绝/已取消；已提交/运行中/已完成/已失败/已取消 | AppChatPanel 规划/工作流/任务阶段（原 statusText 散落映射收编） |

## 3 角色、标签与其它（8 域 40 项）

| 域 | 值集 | 中文标签要点 | 消费点 |
| --- | --- | --- | --- |
| `role`（6） | ADMIN/EDITOR/BUILDER/APPROVER/OPERATOR/USER | 管理员/编辑者/构建者/审批人/运维/使用者 | ChatConfig 允许角色下拉、角色相关面 |
| `trust.label`（3） | LOCAL/INTERNAL/PUBLIC | 本地数据/内部数据/公开数据 | ChatConfig 数据分类要求下拉 |
| `step.verified`（3） | RECEIVED/UNRECEIVED/UNKNOWN | 已收到回执/未收到回执/核对未知 | TasksPage 未决调用核对 |
| `recovery.source`（2） | MANUAL/AUTO | 手动恢复/自动恢复 | TasksPage 恢复面板 |
| `skill.visibility`（4） | PRIVATE/BUSINESS/RESTRICTED/PUBLIC | 私有/业务系统/角色可见/公开 | SkillsPage 访问范围列 |

## 4 错误码→中文处置文案（32 条，`errcode.*`）

主文案=中文处置建议（做什么能解决）；错误码/原始报文收进"详情"折叠（判据 U16-04）。覆盖：

1. **平台 SYS 系（12 条）**：SYS-EGRESS-4031（端点不满足数据所需信任标签）、SYS-APP-4031、SYS-AUTH-403、SYS-MODEL-400/401/413/429/503/504/4001/4002（model-gateway ModelCalls/FrozenModelBindingVerifier 现值）。
2. **contracts/error-codes.md §2 已登记码（20 条）**：PLAN_DIGEST_CHANGED、PLAN_REVISION_CONFLICT、PLAN_NOT_CONFIRMED、PLAN_NOT_VALID、REQUEST_REPLAY、RECONCILIATION_EVIDENCE_CONFLICT、SESSION_TURN_ACTIVE、CONTEXT_BUDGET_EXCEEDED、SUBAGENT_DEPTH_LIMIT、RESOURCE_NOT_LOADABLE、APPROVAL_UNAVAILABLE、MEMORY_VERSION_CONFLICT、STATE_VERSION_CONFLICT、TASK_DISPATCH_STALE、TASK_STEP_STALE、COMPACTION_PAIRING_BROKEN、INTEGRATION_PATH_FORBIDDEN、OUTPUT_TOO_LARGE、SUBAGENT_NO_VALID_CANDIDATE、OUTPUT_SCHEMA_INVALID；另含 APP_BINDING_DENIED（集成方对外响应码）。
3. 消费点：`shared/reason-code-text.ts`（已收编委托 dict，R-3 四码契约回归锁定）、`dictErrorSummary()`（错误串→{主文案, 详情}，ChatConfig 错误折叠）。

## 5 保留原文例外（编码与交付规范 §2.2，不入字典）

应用/技能编码、runId/taskId/callId、digest、版本号、URL/端点、JSON 字段名——等宽 `--font-mono` 呈现（RunList 高级筛选/错误摘要 mono 码、审计 title 悬浮原值、漏配兜底原值同属此列）。

## V-04 补登（2026-12-10）

| 域 | 原值 | 文案 |
| --- | --- | --- |
| integration.environment | production | 生产 |
| integration.environment | staging | 预发 |
| integration.environment | test | 测试 |
| integration.environment | development | 开发 |
| integration.mode | L0 | L0 独立助手 |
| integration.mode | L1 | L1 配置式嵌入 |
| integration.mode | L2 | L2 最小前端接入 |
| integration.mode | L3 | L3 最小身份适配 |
| package.binding | RESOLVED | 已解析 |
| package.binding | UNRESOLVED | 待解析 |
| package.verification | NOT_EVALUATED | 未评测 |
| package.verification | PASSED | 已通过 |
| package.verification | FAILED | 未通过 |
| engine.event | RUN_STARTED | 运行启动 |
| engine.event | RUN_FINISHED | 运行结束 |
| engine.event | RUN_CANCELLED | 运行取消 |
| engine.event | NODE_STARTED | 节点开始 |
| engine.event | NODE_FINISHED | 节点完成 |
| engine.event | NODE_FAILED | 节点失败 |
| engine.event | CHUNK | 输出增量 |
| engine.event | chunk | 输出增量 |
| engine.event | MESSAGE | 消息 |
| engine.event | TOOL_CALL_STARTED | 工具调用开始 |
| engine.event | TOOL_CALL_FINISHED | 工具调用完成 |
| engine.event | TOOL_CALL_FAILED | 工具调用失败 |
| engine.event | WAITING_APPROVAL | 等待人工确认 |
| engine.event | WAITING_STEP | 等待单步放行 |
| engine.event | WAITING_EXTERNAL | 等待外部回执 |
| engine.event | MODEL_DISPATCHED | 模型已派发 |
| engine.event | MODEL_DISPATCH_FAILED | 模型派发失败 |
| engine.event | CANCEL_IN_FLIGHT | 取消进行中 |

### V-02 守卫角色匹配方式

`guard.rolesMode.all` 为“同时具备全部角色”，`guard.rolesMode.any` 为“具备任一角色”。未指定时沿用全部匹配。
