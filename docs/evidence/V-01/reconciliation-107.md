# 调用 107 对账核对

2026-12-10，均为北京时间。结论是本次应用发布预检未生成报告。引擎仍须保留 UNKNOWN，因为当前契约和接口不能把下列运维证据采纳为经摘要核验的调用事实。

- 本机应用日志 `.local/v02-service.log` 在 23:11:16.583 记录 `Goal schema resource missing`。调用栈经 AppController.precheck、AppPublicationService.precheck 第 143 行进入 typeChecks，第 683 行初始化 GoalContract 失败。报告写入在该方法第 276 行，位于异常之后。
- 只读查询 `app.publish_report`，租户 local-v12、应用 ap-build-assistant、23:11:10 至 23:11:30 内创建的报告共 0 条。后续独立预检成功不能替代调用 107 的结果。
- `engine.tool_call.id=107` 为 UNKNOWN，对应 DEBUG 运行 136 为 WAITING_EXTERNAL，没有关联的 `engine.task_step`。因此任务步骤对账接口没有可传入的合法步骤。
- `ExecutionRecovery.recover` 已调用技能服务受控对账。核对时 `skill.reconciliation_note` 中该调用已有 58 条 AUTHORIZATION_DENIED，当前恢复主体不能覆盖历史范围。原版本契约的 `reconciliation` 为空，即使满足权限也没有按原幂等键查询业务终态的端点。
- `ExecutionRecovery.adopt` 从技能服务读取并核对原事实摘要。未发现允许以日志替代该证据的 DEBUG 对账入口。本次未补签、重发原请求、变更授权或修改数据库状态。如需消除等待，应另行设计具备审批和审计的历史 DEBUG 事实补录流程。
