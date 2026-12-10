// U16（台账 v1.185）：全站中文显示规范——枚举字典化。
// 本文件是全站唯一的枚举→中文文案映射点：表格列、下拉选项、StatusTag、消息卡、
// 详情页一律经 dict() 取文案，组件内不得散落三元翻译（编码与交付规范 §2）。
//
// 规则：
// - 键形如 "域.枚举值"（域=业务域前缀，值=接口原始枚举值，只动显示层不改载荷）；
// - dict(key) 返回中文标签；可附 title 一句话说明（StatusTag 悬浮、下拉提示复用）；
// - 漏配可发现：查不到的键兜底显示原值 + console.warn（开发期暴露，判据 U16-05）；
// - 新增枚举必须先在 dict-初始清单.md 登记再使用。

export interface DictEntry {
  /** 中文标签（下拉/表格列/标签主文案）。 */
  label: string;
  /** 可选一句话说明（title 悬浮/详情折叠复用）。 */
  title?: string;
}

/**
 * 全站枚举字典。键 "域.枚举值"，值为中文标签或 {label, title}。
 * 域名约定（与 dict-初始清单.md 章节一一对应）：
 *  run.status 运行状态 / task.state 任务状态 / task.mode 任务模式 / task.action 任务动作 /
 *  report.status 评测报告状态 / report.result 用例结果 / report.attribution 失败归因 /
 *  report.assertion 断言七模式 / skill.status 技能状态 / skill.kind 技能分型 /
 *  skill.type 技能技术类型 / skill.visibility 访问范围 / resource.status 资源通用状态（原
 *  resource-format 散落映射收编）/ app.status 应用状态 /
 *  app.type 应用类型 / node.type 流程节点十类 / approval.status 审批状态 /
 *  release.status 发布状态 / integration.status 集成资源状态 / audit.type 审计事件类型 /
 *  node.status 节点状态 / diag.status 集成诊断 / onboarding.session.status 引导会话 /
 *  step.status 引导步骤 / template.kind 引导模板种类 / plan.status 规划状态 /
 *  plan.stage 规划阶段 / role 平台角色 / trust.label 数据信任标签 / step.verified 对账核对结果 /
 *  recovery.source 恢复来源 / errcode 错误码处置文案 / trigger 用途（运行触发类型）
 */
const DICT: Record<string, DictEntry | string> = {
  "guard.rolesMode.all": "同时具备全部角色",
  "guard.rolesMode.any": "具备任一角色",
  // 集成环境与等级、能力包绑定与评测、调试事件（保留原始大小写）。
  "integration.environment.production": "生产",
  "integration.environment.staging": "预发",
  "integration.environment.test": "测试",
  "integration.environment.development": "开发",
  "integration.mode.L0": "L0 独立助手",
  "integration.mode.L1": "L1 配置式嵌入",
  "integration.mode.L2": "L2 最小前端接入",
  "integration.mode.L3": "L3 最小身份适配",
  "package.binding.RESOLVED": "已解析",
  "package.binding.UNRESOLVED": "待解析",
  "package.verification.NOT_EVALUATED": "未评测",
  "package.verification.PASSED": "已通过",
  "package.verification.FAILED": "未通过",
  "engine.event.RUN_STARTED": "运行启动",
  "engine.event.RUN_FINISHED": "运行结束",
  "engine.event.RUN_CANCELLED": "运行取消",
  "engine.event.NODE_STARTED": "节点开始",
  "engine.event.NODE_FINISHED": "节点完成",
  "engine.event.NODE_FAILED": "节点失败",
  "engine.event.CHUNK": "输出增量",
  "engine.event.chunk": "输出增量",
  "engine.event.MESSAGE": "消息",
  "engine.event.TOOL_CALL_STARTED": "工具调用开始",
  "engine.event.TOOL_CALL_FINISHED": "工具调用完成",
  "engine.event.TOOL_CALL_FAILED": "工具调用失败",
  "engine.event.WAITING_APPROVAL": "等待人工确认",
  "engine.event.WAITING_STEP": "等待单步放行",
  "engine.event.WAITING_EXTERNAL": "等待外部回执",
  "engine.event.MODEL_DISPATCHED": "模型已派发",
  "engine.event.MODEL_DISPATCH_FAILED": "模型派发失败",
  "engine.event.CANCEL_IN_FLIGHT": "取消进行中",

  // ── 运行状态（engine.run.status；RunList/RunDetail/确认中心共用）────────
  "run.status.PENDING": { label: "待运行", title: "运行已登记，尚未开始执行" },
  "run.status.QUEUED": { label: "排队中", title: "已进入执行队列等待调度" },
  "run.status.RUNNING": { label: "运行中" },
  "run.status.WAITING_APPROVAL": { label: "等待确认", title: "运行暂停等待人工确认，请到确认中心处理" },
  "run.status.WAITING_EXTERNAL": { label: "等待外部", title: "等待外部系统回执或回调" },
  "run.status.WAITING_STEP": { label: "等待单步放行" },
  "run.status.SUCCEEDED": { label: "成功" },
  "run.status.FAILED": { label: "失败" },
  "run.status.CANCELLED": { label: "已取消" },
  "run.status.ERROR": { label: "执行出错" },
  "run.status.DISABLED": { label: "已停用" },

  // ── 任务状态（task-states 契约 13 态管道；TasksPage 状态管道/任务卡/步骤树共用）──
  "task.state.ACCEPTED": { label: "已受理", title: "任务已受理，等待调度" },
  "task.state.QUEUED": { label: "排队", title: "已进入执行队列" },
  "task.state.RUNNING": { label: "运行" },
  "task.state.PLANNING": { label: "规划中", title: "正在生成执行计划" },
  "task.state.PLAN_READY": { label: "计划就绪", title: "计划已生成，待确认后执行" },
  "task.state.WAITING_APPROVAL": { label: "等待确认", title: "等待人工确认计划或调用" },
  "task.state.WAITING_EXTERNAL": { label: "等待外部", title: "等待外部系统回执" },
  "task.state.WAITING_DEPENDENCIES": { label: "等待上游", title: "等待上游任务或依赖就绪" },
  "task.state.WAITING_RECONCILIATION": { label: "等待对账", title: "存在待对账的外部调用" },
  "task.state.NEEDS_INPUT": { label: "待补参", title: "缺少必要输入，需要补充信息后继续" },
  "task.state.SUCCEEDED": { label: "成功" },
  "task.state.FAILED": { label: "失败" },
  "task.state.CANCELLED": { label: "已取消" },

  // ── 任务模式（受理 mode 必填：PLAN=先规划后执行，AGENT=直接执行）────────
  "task.mode.PLAN": { label: "规划", title: "先生成计划并确认，再按计划执行" },
  "task.mode.AGENT": { label: "执行", title: "跳过规划确认，由执行代理直接执行" },
  // Plan/Agent 口径（卡面 §2.1：模式 Plan/Agent→规划/执行）
  "task.mode.Plan": { label: "规划" },
  "task.mode.Agent": { label: "执行" },

  // ── 评测报告状态（EvaluationService 报告级）────────────────────────────
  "report.status.PENDING": { label: "排队中" },
  "report.status.CREATED": { label: "已创建" },
  "report.status.READY": { label: "准备中" },
  "report.status.RUNNING": { label: "运行中" },
  "report.status.WAITING_EXTERNAL": { label: "等待外部任务" },
  "report.status.WAITING_APPROVAL": { label: "等待人工确认" },
  "report.status.WAITING_STEP": { label: "等待单步放行" },
  "report.status.SUCCEEDED": { label: "执行成功" },
  "report.status.FAILED": { label: "执行失败" },
  "report.status.CANCELLED": { label: "已取消" },
  "report.status.ERROR": { label: "执行出错" },
  "report.status.ACCEPTED": { label: "评测已通过", title: "报告通过门禁，可用于发布" },
  "report.status.REJECTED": { label: "评测未通过", title: "报告未达阈值或含回归，不可发布" },

  // ── 评测用例结果（报告内单条用例的展示结论）────────────────────────────
  "report.result.PASS": { label: "通过" },
  "report.result.OUTPUT_MISMATCH": { label: "输出不符", title: "实际输出与预期断言不一致" },
  "report.result.ERROR": { label: "执行出错" },

  // ── 失败归因三值（EvaluationService/EvaluationConversations）────────────
  "report.attribution.NONE": { label: "无归因", title: "用例通过或未产生失败归因" },
  "report.attribution.CONVERSATION_FAILURE": { label: "应用侧失败", title: "应用/模型执行链路失败" },
  "report.attribution.DEPENDENCY_FAILURE": { label: "依赖侧失败", title: "外部依赖（模型/技能/端点）失败" },

  // ── 断言七模式（contracts monitor/EvaluationAssertions）────────────────
  "report.assertion.EXACT": { label: "严格相等", title: "整份输出逐字段相等" },
  "report.assertion.JSON_SUBSET": { label: "JSON 子集", title: "期望值是输出的子集" },
  "report.assertion.TEXT_EQUALS": { label: "文本相等", title: "输出文本与期望一致" },
  "report.assertion.CONTAINS": { label: "包含片段", title: "输出包含期望片段" },
  "report.assertion.REGEX": { label: "正则匹配", title: "输出匹配期望正则" },
  "report.assertion.SCHEMA": { label: "Schema 校验", title: "输出符合期望 JSON Schema" },
  "report.assertion.NUMERIC_TOLERANCE": { label: "数值容差", title: "数值差在容差范围内" },

  // ── 技能状态（skill-registry 草稿与版本状态）────────────────────────────
  "skill.status.DRAFT": { label: "草稿", title: "尚未发布，仅编辑者可见" },
  "skill.status.PUBLISHED": { label: "已发布" },
  "skill.status.DISABLED": { label: "已停用" },
  "skill.status.ARCHIVED": { label: "已归档" },
  "skill.status.DEPRECATED": { label: "已废弃" },
  "skill.status.SUPERSEDED": { label: "已替代" },
  "skill.status.ACTIVE": { label: "启用" },
  "skill.status.ENABLED": { label: "启用" },
  "skill.status.PENDING": { label: "待处理" },

  // ── 技能分型与技术类型（skill-precheck：GUIDE=引导，其余 TOOL；HTTP/MCP 为技术形态）──
  "skill.kind.TOOL": { label: "工具", title: "可调用的业务能力技能" },
  "skill.kind.GUIDE": { label: "引导", title: "引导式技能：辅助完成配置流程" },
  "skill.type.HTTP": { label: "HTTP 接口" },
  "skill.type.MCP": { label: "MCP 工具" },
  "skill.type.TOOL": { label: "工具" },

  // ── 技能访问范围（accessPolicy.visibility）──────────────────────────────
  "skill.visibility.PRIVATE": { label: "私有" },
  "skill.visibility.BUSINESS": { label: "业务系统" },
  "skill.visibility.RESTRICTED": { label: "角色可见" },
  "skill.visibility.PUBLIC": { label: "公开" },

  // ── 应用状态（app-management 草稿与发布状态）────────────────────────────
  "app.status.DRAFT": { label: "草稿", title: "尚未发布，仅编辑者可见" },
  "app.status.PUBLISHED": { label: "已发布" },
  "app.status.DISABLED": { label: "已停用" },
  "app.status.ARCHIVED": { label: "已归档" },
  "app.status.DEPRECATED": { label: "已废弃" },
  "app.status.SUPERSEDED": { label: "已替代" },

  // ── 应用类型（CHAT=对话应用 / FLOW=流程应用）────────────────────────────
  "app.type.CHAT": { label: "对话", title: "对话式应用：模型+提示词+技能组合" },
  "app.type.FLOW": { label: "流程", title: "流程式应用：画布编排节点图" },

  // ── 流程节点十类（AppPublicationService.typeChecks 白名单）──────────────
  "node.type.START": { label: "开始" },
  "node.type.END": { label: "结束" },
  "node.type.LLM": { label: "模型" },
  "node.type.SKILL": { label: "技能" },
  "node.type.CONDITION": { label: "条件" },
  "node.type.CODE": { label: "代码" },
  "node.type.RETRIEVE": { label: "检索" },
  "node.type.CONFIRM": { label: "确认" },
  "node.type.AGENT": { label: "代理" },
  "node.type.ONTOLOGY": { label: "本体" },

  // ── 审批状态（platform-authorization / 发布门禁）────────────────────────
  "approval.status.PENDING": { label: "待审批" },
  "approval.status.APPROVED": { label: "已批准" },
  "approval.status.REJECTED": { label: "已拒绝" },
  "approval.status.EXPIRED": { label: "已过期" },
  "approval.status.CANCELLED": { label: "已取消" },

  // ── 发布/配置生效状态（ConfigRelease / 环境绑定）────────────────────────
  "release.status.ACTIVE": { label: "已生效" },
  "release.status.APPROVED": { label: "已批准" },
  "release.status.PENDING": { label: "待生效" },
  "release.status.DISABLED": { label: "已停用" },
  "release.status.ARCHIVED": { label: "已归档" },

  // ── 集成资源状态（连接档案/环境绑定/集成配置）────────────────────────────
  "integration.status.APPROVED": { label: "已批准" },
  "integration.status.ACTIVE": { label: "已生效" },
  "integration.status.DISABLED": { label: "已停用" },
  "integration.status.DRAFT": { label: "草稿" },
  "integration.status.PENDING": { label: "待审批" },
  "integration.status.REJECTED": { label: "已拒绝" },

  // ── 审计事件类型（engine.run_event.type + 集成票据审计；AuditPage）───────
  "audit.type.RUN_STARTED": { label: "运行启动" },
  "audit.type.RUN_FINISHED": { label: "运行结束" },
  "audit.type.APPROVAL_RECORDED": { label: "审批已记录" },
  "audit.type.APPROVAL_DONE": { label: "审批完成" },
  "audit.type.CANCEL_IN_FLIGHT": { label: "取消进行中" },
  "audit.type.PROCESS_CANCEL_RECEIPT": { label: "取消回执" },
  "audit.type.MODEL_DISPATCHED": { label: "模型已派发" },
  "audit.type.MODEL_DISPATCH_FAILED": { label: "模型派发失败" },
  "audit.type.MODEL_OUTPUT_VALIDATED": { label: "模型输出已校验" },
  "audit.type.NODE_FAILED": { label: "节点失败" },
  "audit.type.INTEGRATION_PATH_FORBIDDEN": { label: "集成路径被拒", title: "集成票据访问了未登记接口（已拒绝并审计）" },
  "audit.type.INTEGRATION_TASK_CANCEL": { label: "集成任务取消" },

  // ── 运行触发用途（engine.run.trigger_type；RunList「用途」列）────────────
  "trigger.CHAT": { label: "对话" },
  "trigger.TASK": { label: "任务" },
  "trigger.DEBUG": { label: "调试" },
  "trigger.EVALUATION": { label: "评测" },
  "trigger.MANUAL": { label: "手动" },
  "trigger.DEMO": { label: "演示" },
  "trigger.PORTAL": { label: "门户" },

  // ── 平台角色（guard.roles / 角色矩阵）────────────────────────────────────
  "role.ADMIN": { label: "管理员" },
  "role.EDITOR": { label: "编辑者" },
  "role.BUILDER": { label: "构建者" },
  "role.APPROVER": { label: "审批人" },
  "role.OPERATOR": { label: "运维" },
  "role.USER": { label: "使用者" },

  // ── 数据信任标签（供应商/应用数据分类要求）──────────────────────────────
  "trust.label.LOCAL": { label: "本地数据", title: "仅本机/内网数据处理" },
  "trust.label.INTERNAL": { label: "内部数据", title: "组织内部数据处理" },
  "trust.label.PUBLIC": { label: "公开数据", title: "可出网云端处理" },

  // ── 任务动作（服务端 availableActions 的按钮文案映射；未知动作不渲染）──────
  "task.action.VIEW_DEPENDENCIES": { label: "查看依赖链" },
  "task.action.CANCEL": { label: "取消" },
  "task.action.GOTO_CONFIRM": { label: "去确认" },
  "task.action.VIEW_EXTERNAL": { label: "查看外部引用" },
  "task.action.TRACK_EXTERNAL": { label: "查证外部任务" },
  "task.action.ADOPT_EXTERNAL": { label: "采纳外部结果" },
  "task.action.RETRY": { label: "重发调用" },
  "task.action.DISCLOSE": { label: "披露待对账" },
  "task.action.RESUME": { label: "恢复" },
  "task.action.REISSUE": { label: "重新发起" },
  "task.action.EXPORT": { label: "导出结果" },

  // ── 对账核对结果（TasksPage 未决调用）────────────────────────────────────
  "step.verified.RECEIVED": { label: "已收到回执" },
  "step.verified.UNRECEIVED": { label: "未收到回执" },
  "step.verified.UNKNOWN": { label: "核对未知" },

  // ── 恢复来源（任务恢复面板）──────────────────────────────────────────────
  "recovery.source.MANUAL": { label: "手动恢复" },
  "recovery.source.AUTO": { label: "自动恢复" },

  // ── 资源通用状态（原 resource-format.statusLabels 散落映射收编：
  //    技能/应用/模型/模板等资源列表共用的状态标签集，语义按资源中性表述）──
  "resource.status.DRAFT": { label: "草稿", title: "尚未发布，仅编辑者可见" },
  "resource.status.PUBLISHED": { label: "已发布" },
  "resource.status.DISABLED": { label: "已停用" },
  "resource.status.ARCHIVED": { label: "已归档" },
  "resource.status.DEPRECATED": { label: "已废弃" },
  "resource.status.SUPERSEDED": { label: "已替代" },
  "resource.status.ACTIVE": { label: "启用" },
  "resource.status.ENABLED": { label: "启用" },
  "resource.status.QUEUED": { label: "排队中" },
  "resource.status.RUNNING": { label: "运行中" },
  "resource.status.WAITING_APPROVAL": { label: "等待确认" },
  "resource.status.WAITING_EXTERNAL": { label: "等待外部" },
  "resource.status.SUCCEEDED": { label: "成功" },
  "resource.status.FAILED": { label: "失败" },
  "resource.status.CANCELLED": { label: "已取消" },
  "resource.status.PENDING": { label: "待处理" },
  "resource.status.ACCEPTED": { label: "已通过" },
  "resource.status.REJECTED": { label: "已拒绝" },

  // ── 模型条目能力（model-gateway capabilities 数组枚举；U05 能力卡片墙徽标）──
  // 数据来源=模型条目 capability 字段；未知值由 dict() 兜底显示原值并 console.warn（U16-05）。
  "model.capability.chat": { label: "对话", title: "基础对话补全能力" },
  "model.capability.tools": { label: "工具调用", title: "可在对话中调用已绑定技能" },
  "model.capability.json_mode": { label: "结构化输出", title: "支持 JSON Schema 约束的结构化输出" },
  "model.capability.reasoning": { label: "深度推理", title: "具备链式推理能力" },
  "model.capability.vision": { label: "图像理解", title: "可理解图像输入" },

  // ── 节点状态（RunDetail 节点表/时间线；词表与运行状态一致，域分立便于按面治理）──
  "node.status.PENDING": { label: "待运行" },
  "node.status.QUEUED": { label: "排队中" },
  "node.status.RUNNING": { label: "运行中" },
  "node.status.WAITING_APPROVAL": { label: "等待确认" },
  "node.status.WAITING_EXTERNAL": { label: "等待外部" },
  "node.status.WAITING_STEP": { label: "等待单步放行" },
  "node.status.SUCCEEDED": { label: "成功" },
  "node.status.FAILED": { label: "失败" },
  "node.status.CANCELLED": { label: "已取消" },
  "node.status.ERROR": { label: "执行出错" },

  // ── 集成诊断阶段状态（integration-console diagnoseStages）────────────────
  "diag.status.OK": { label: "正常" },
  "diag.status.WARN": { label: "有警告" },
  "diag.status.BLOCKED": { label: "被阻断" },
  "diag.status.UNKNOWN": { label: "未知" },

  // ── 上线引导会话状态与步骤状态（OnboardingSessions）──────────────────────
  "onboarding.session.status.DRAFT": { label: "草稿" },
  "onboarding.session.status.RUNNING": { label: "进行中" },
  "onboarding.session.status.PUBLISHED": { label: "已发布" },
  "onboarding.session.status.CANCELLED": { label: "已取消" },
  "onboarding.session.status.FAILED": { label: "失败" },
  "step.status.PENDING": { label: "待处理" },
  "step.status.RUNNING": { label: "运行中" },
  "step.status.SUCCEEDED": { label: "成功" },
  "step.status.FAILED": { label: "失败" },
  "step.status.CANCELLED": { label: "已取消" },

  // ── 上线引导模板种类（OnboardingTemplate.KINDS）──────────────────────────
  "template.kind.QUERY": { label: "查询", title: "只读查询模板" },
  "template.kind.FILE_ANALYSIS": { label: "文件分析", title: "文件链路分析模板（INT-02 未开放选择）" },
  "template.kind.CONTROLLED_WRITE": { label: "受控写入", title: "受控写入模板（随确认机制开放）" },

  // ── 业务变更规划状态与阶段（satellite-planning/user-governance 演示面）────
  "plan.status.SUCCEEDED": { label: "已完成" },
  "plan.status.RUNNING": { label: "进行中" },
  "plan.status.PLANNING": { label: "规划中" },
  "plan.status.PENDING": { label: "待处理" },
  "plan.status.WAITING_APPROVAL": { label: "等待人工确认" },
  "plan.status.NEEDS_INPUT": { label: "需要补充信息" },
  "plan.status.NO_WINDOW": { label: "没有可用窗口" },
  "plan.status.BLOCKED": { label: "约束不满足" },
  "plan.status.REJECTED": { label: "已拒绝" },
  "plan.status.CANCELLED": { label: "已取消" },
  "plan.stage.SUBMITTED": { label: "已提交" },
  "plan.stage.RUNNING": { label: "运行中" },
  "plan.stage.SUCCEEDED": { label: "已完成" },
  "plan.stage.FAILED": { label: "已失败" },
  "plan.stage.CANCELLED": { label: "已取消" },

  // ── 错误码→中文处置文案（contracts/error-codes.md §2 + 平台 SYS 系）──────
  // 主文案给"做什么能解决"，错误码本身收进详情折叠（判据 U16-04）。
  "errcode.SYS-EGRESS-4031": {
    label: "当前模型端点的信任级别不满足数据要求：请改用更高级别信任的端点，或降低本应用的数据分类要求后重试。",
    title: "SYS-EGRESS-4031 端点不满足数据所需信任标签",
  },
  "errcode.SYS-APP-4031": {
    label: "应用尚未发布或已变更：请先完成发布验收，再发起对话。",
    title: "SYS-APP-4031 应用配置不可用",
  },
  "errcode.SYS-AUTH-403": {
    label: "没有执行该操作的权限：请确认账号角色，或联系管理员授权。",
    title: "SYS-AUTH-403 权限不足",
  },
  "errcode.SYS-MODEL-400": {
    label: "请求参数不完整：请检查对话配置（模型绑定、提示词与输入参数）后重试。",
    title: "SYS-MODEL-400 模型请求参数错误",
  },
  "errcode.SYS-MODEL-401": {
    label: "模型端点鉴权失败：请检查供应商密钥配置或密钥引用是否有效。",
    title: "SYS-MODEL-401 模型端点认证失败",
  },
  "errcode.SYS-MODEL-413": {
    label: "输入内容过长：请精简对话输入或缩减引用材料后重试。",
    title: "SYS-MODEL-413 请求超出模型上下文长度",
  },
  "errcode.SYS-MODEL-429": {
    label: "模型调用过于频繁：请稍后重试；连续出现时联系管理员调整配额。",
    title: "SYS-MODEL-429 触发限流",
  },
  "errcode.SYS-MODEL-503": {
    label: "模型服务暂时不可用：请稍后重试；持续失败时检查模型端点健康状态。",
    title: "SYS-MODEL-503 模型端点不可用",
  },
  "errcode.SYS-MODEL-504": {
    label: "模型响应超时：请稍后重试；持续超时时更换更快的模型条目。",
    title: "SYS-MODEL-504 模型端点响应超时",
  },
  "errcode.SYS-MODEL-4001": {
    label: "模型返回内容无法解析：请重试一次；重复出现时检查模型条目的协议配置。",
    title: "SYS-MODEL-4001 模型输出解析失败",
  },
  "errcode.SYS-MODEL-4002": {
    label: "模型输出未通过校验：请调整提示词或输入后重试。",
    title: "SYS-MODEL-4002 模型输出校验未通过",
  },
  "errcode.APP_BINDING_DENIED": {
    label: "该票据只能访问绑定应用的已登记接口：请核对出票策略白名单后重新出票。",
    title: "APP_BINDING_DENIED 出票访问被拒",
  },
  "errcode.PLAN_DIGEST_CHANGED": {
    label: "计划已被更新：请刷新后基于最新计划重新确认执行。",
    title: "PLAN_DIGEST_CHANGED 计划摘要与固化版本不符",
  },
  "errcode.PLAN_REVISION_CONFLICT": {
    label: "计划已有新版本：请刷新页面查看最新修订后再操作。",
    title: "PLAN_REVISION_CONFLICT 修订基线过期",
  },
  "errcode.PLAN_NOT_CONFIRMED": {
    label: "计划尚未确认或确认已过期：请到计划卡/确认中心重新确认所选版本。",
    title: "PLAN_NOT_CONFIRMED 缺少有效确认凭据",
  },
  "errcode.PLAN_NOT_VALID": {
    label: "所选计划版本未通过校验，无法确认：请先处理校验问题或改选其他版本。",
    title: "PLAN_NOT_VALID 计划版本校验未通过",
  },
  "errcode.REQUEST_REPLAY": {
    label: "请求编号已被其他内容使用：请刷新后重新提交（系统会自动生成新编号）。",
    title: "REQUEST_REPLAY 幂等编号冲突",
  },
  "errcode.RECONCILIATION_EVIDENCE_CONFLICT": {
    label: "对账证据已变化：请刷新未决调用列表，按最新核对结果重新处置。",
    title: "RECONCILIATION_EVIDENCE_CONFLICT 对账证据不符",
  },
  "errcode.SESSION_TURN_ACTIVE": {
    label: "上一轮回答仍在执行：请等待当前轮结束后再发送新消息。",
    title: "SESSION_TURN_ACTIVE 会话轮次冲突",
  },
  "errcode.CONTEXT_BUDGET_EXCEEDED": {
    label: "必需材料超出上下文窗口：请减少引用材料或拆分任务后重试。",
    title: "CONTEXT_BUDGET_EXCEEDED 上下文预算超限",
  },
  "errcode.SUBAGENT_DEPTH_LIMIT": {
    label: "子任务嵌套层级已达上限：请减少委托层级或拆分主任务。",
    title: "SUBAGENT_DEPTH_LIMIT 子代理深度超限",
  },
  "errcode.RESOURCE_NOT_LOADABLE": {
    label: "应用依赖的资源装载失败：请检查模型、插件、技能与连接配置后重试。",
    title: "RESOURCE_NOT_LOADABLE 轻量装载失败",
  },
  "errcode.APPROVAL_UNAVAILABLE": {
    label: "审批通道暂不可用（fail-closed 拒绝）：请稍后重试或联系管理员。",
    title: "APPROVAL_UNAVAILABLE 审批通道不可用",
  },
  "errcode.MEMORY_VERSION_CONFLICT": {
    label: "记忆已被其他操作更新：请刷新后基于最新版本重新编辑。",
    title: "MEMORY_VERSION_CONFLICT 记忆版本冲突",
  },
  "errcode.STATE_VERSION_CONFLICT": {
    label: "状态已被其他操作更新：请刷新页面后按最新状态重试。",
    title: "STATE_VERSION_CONFLICT 状态版本不一致",
  },
  "errcode.TASK_DISPATCH_STALE": {
    label: "分派回执迟到：任务已被接管或代次过期，已转对账留痕。",
    title: "TASK_DISPATCH_STALE 晚到分派回执",
  },
  "errcode.TASK_STEP_STALE": {
    label: "步骤状态已更新：本次迟到提交不覆盖最新状态。",
    title: "TASK_STEP_STALE 步骤条件更新未命中",
  },
  "errcode.COMPACTION_PAIRING_BROKEN": {
    label: "上下文压缩被拒绝：存在未闭合的工具调用记录，已保留原始上下文。",
    title: "COMPACTION_PAIRING_BROKEN 压缩区间拆开未闭合配对",
  },
  "errcode.INTEGRATION_PATH_FORBIDDEN": {
    label: "外部票据访问了未登记接口，已拒绝并记录审计：请核对出票策略白名单。",
    title: "INTEGRATION_PATH_FORBIDDEN 路径越权（审计事件码）",
  },
  "errcode.OUTPUT_TOO_LARGE": {
    label: "工具输出超出大小上限：请在工具契约中声明分页参数，或缩小输出范围后重试。",
    title: "OUTPUT_TOO_LARGE 工具输出超限",
  },
  "errcode.SUBAGENT_NO_VALID_CANDIDATE": {
    label: "全部规划候选均无效，任务失败：请调整目标描述或补充约束后重新发起。",
    title: "SUBAGENT_NO_VALID_CANDIDATE 无有效规划候选",
  },
  "errcode.OUTPUT_SCHEMA_INVALID": {
    label: "模型输出不符合 Schema：请检查输出格式要求或调整提示词后重试。",
    title: "OUTPUT_SCHEMA_INVALID 输出 Schema 校验失败",
  },
};

/** 是否存在已登记的字典项。 */
export function dictHas(key: string): boolean {
  return Object.prototype.hasOwnProperty.call(DICT, key);
}

/**
 * 查字典项：已知键返回 {label, title?}；未知键返回 undefined。
 * 需要区分"未登记"与"兜底原值"的调用方（如 reasonCodeText）使用本函数。
 */
export function dictEntry(key: string): DictEntry | undefined {
  if (typeof key !== "string") return undefined;
  if (!dictHas(key)) return undefined;
  const value = DICT[key];
  return typeof value === "string" ? { label: value } : { ...value };
}

/**
 * 全站唯一枚举文案入口：dict("域.枚举值") → 中文标签。
 * 漏配兜底：显示原值（键的最后一段=枚举值本身）+ console.warn("dict missing: 域.值")
 * （判据 U16-05）。空值（undefined/空串）返回占位符 fallback，不告警（空值不是漏配）。
 */
export function dict(key: string | null | undefined, fallback = "—"): string {
  if (key === null || key === undefined || key === "") return fallback;
  const entry = dictEntry(key);
  if (entry) return entry.label;
  if (typeof console !== "undefined") console.warn(`dict missing: ${key}`);
  return key.slice(key.lastIndexOf(".") + 1);
}

/**
 * 便捷组合键：dictValue("run.status", row.status) 等价 dict("run.status." + value)。
 * 值为空时返回占位符，不产生 "域.undefined" 之类的坏键；漏配兜底显示原值。
 */
export function dictValue(domain: string, value: string | null | undefined, fallback = "—"): string {
  if (value === null || value === undefined || value === "") return fallback;
  const key = `${domain}.${value}`;
  const entry = dictEntry(key);
  if (entry) return entry.label;
  // 值本身也可能含点号，已知域时保留完整原值。
  if (typeof console !== "undefined") console.warn(`dict missing: ${key}`);
  return value;
}

/**
 * 字典域的下拉选项：遍历该域全部键生成 [{value, label}]（卡面 §2.2：下拉选项=字典键集合生成）。
 * 未知域返回空数组（调用方自行兜底）。返回顺序即登记顺序（状态域按生命周期排列）。
 */
export function dictOptions(domain: string): Array<{ value: string; label: string; title?: string }> {
  const prefix = `${domain}.`;
  const options: Array<{ value: string; label: string; title?: string }> = [];
  for (const key of Object.keys(DICT)) {
    if (!key.startsWith(prefix)) continue;
    const entry = dictEntry(key)!;
    options.push({ value: key.slice(prefix.length), label: entry.label, title: entry.title });
  }
  return options;
}

/**
 * 错误串→用户面呈现（卡面 §2.4 / 编码与交付规范 §2.3：主文案=中文处置建议，
 * 错误码/原始报文收进"详情"折叠）。识别形如 "SYS-EGRESS-4031: xxx" 的 "码: 文本"
 * 结构：已知码取 errcode.* 处置文案为主文案；未知码原文本为主文案、码进详情。
 */
export function dictErrorSummary(
  raw: string | null | undefined,
): { main: string; detail?: string } {
  const text = typeof raw === "string" ? raw.trim() : "";
  if (!text) return { main: "" };
  const matched = text.match(/^([A-Z][A-Z0-9]*(?:-[A-Z0-9]+)+)\s*[:：]\s*([\s\S]+)$/);
  const code = matched?.[1];
  const rest = matched?.[2]?.trim();
  if (code) {
    const entry = dictEntry(`errcode.${code}`);
    if (entry) {
      const detail = rest && rest !== entry.label ? `${code} · ${rest}` : code;
      return { main: entry.label, detail };
    }
    return { main: rest || text, detail: code };
  }
  return { main: text };
}
