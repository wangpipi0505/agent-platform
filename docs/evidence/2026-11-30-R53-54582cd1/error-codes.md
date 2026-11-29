# 六类错误码实测

候选 `54582cd1`。网关项比对 E2 响应与审计的 trace。五个引擎项使用同一候选代码和隔离 PostgreSQL，分别核对异常、持久化状态或终态事件。两条补充用例只加入测试源集。

| 契约 | 操作与实测 | 来源 |
| --- | --- | --- |
| `TASK_DISPATCH_STALE` | 原租约过期，第二个执行者取得新代次。旧代次提交得到 409，产生 `RECONCILIATION_REQUIRED`。新代次只提交一次。 | 本地 `TaskDispatchTest.takeoverRejectsStaleReceiptThenNewGenerationCommitsOnce`。[回归记录](regression-summary.json) |
| `TASK_STEP_STALE` | 领取分派后取消步骤，再用原代次完结。409，步骤仍为 CANCELLED、结果摘要为空，新增一条对账审计。 | 本地 [测试用例](probes/TaskStepStaleEvidenceTest.java) · [运行输出](error-probes.txt) |
| `COMPACTION_PAIRING_BROKEN` | 在隔离会话的压缩范围中保留一次未配对的工具调用。强制压缩被拒 409。 | 本地 [测试用例](probes/CompactionErrorEvidenceTest.java) · [运行输出](error-probes.txt) |
| `INTEGRATION_PATH_FORBIDDEN` | 真实集成票请求恢复，外层收到 403 `APP_BINDING_DENIED`，同一 trace 在 gateway 中出现白名单拒绝审计。额外的取消请求得到 403 `IAM_AUTHORITY_FORBIDDEN`，四个服务查不到相应白名单审计。 | [E2 按 trace 核对](audit-check.txt) |
| `MODEL_SWITCH_COMPACTION_FAILED` | 超出目标窗口时，浓缩器失败，观察到专用异常和 502。契约表 §3 仍为待登记。 | 本地 [测试用例](probes/CompactionErrorEvidenceTest.java) · [运行输出](error-probes.txt) |
| `SUBAGENT_NO_VALID_CANDIDATE` | 两个候选都失败。合并写入父任务 FAILED，详情和 TASK_FINISHED 均带原因码，重放不改结果。 | 本地 `SubagentPlanningTest.allFailuresMergeFailsParentWithNoValidCandidateReason`。[回归记录](regression-summary.json) |
