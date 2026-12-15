# M3 full 本地写确认与结果核对

2026-12-15 验证台账 14 的 PostgreSQL 确认和派发适配。以 `7c4271c3` 的本机工作区加本次改动复跑。真实 PostgreSQL 16.16 运行于只启用 `lo` 的 WSL 独立网络命名空间，写工具均为同一命名空间的 HTTP 桩。[full 写确认契约](../../../contracts/agent-runtime/full-task-journal.md#full-本地确认)

| 验收 | 实测结果 |
| --- | --- |
| 等待审批与持久化 | 经过 `RuntimeExecution` 的 full 写工具在批准前收到 0 次出站。第二实例从 PostgreSQL 读取同一待确认单并导入 HMAC 签名的批准。在相同租约内消费批准，桩收到 1 次请求，幂等键与 PG 中已关联该批准的派发记录一致。再次执行回读结果，请求数仍为 1。缺少批准或试图引用尚未消费的批准时，V004 的数据库约束拒绝写入。 |
| 拒绝与时效 | 参数和签名动作摘要变化均拒绝。审批拒绝后同一任务的接管实例仍无法出站。批准过期、租约换代，以及已持有批准但宿主授权已过期，均为 0 次出站。新代次生成独立的审批单。 |
| 结果未知 | HTTP 桩返回 503 后 PostgreSQL 保持等待核对。换发布重提同一意图仍只计原有 1 次出站。签名确认已生效时，省略或替换结果 JSON 均拒绝。匹配结果摘要的回执导入后回读已核对结果，重复导入及续跑均无额外出站。 |
| 兼容 | V004 在空库初始化及 TLS 校验用例中通过。原 V002 的检查点和租约测试单独复跑。Lite 的本地签名确认、计划和工具调用回归均通过。 |

定向写确认和 Lite/Core 回归 **20 项通过**，PG 初始化与安全配置 **12 项通过**，原 V002 任务仓储 **8 项通过**。各组失败、异常和跳过均为 0。仓库契约检查通过。基础提交加新增测试时，因缺少 full 写确认适配而编译失败。

本次审核通过签名回执取证。full 的 TTY 入口复用现有本地审核人认证和明确确认交互，完整 CLI 演练由 M3 整体联调记录。业务工具出站全部指向回环桩。

```sh
export AGENT_FULL_WRITE_TEST_JDBC_URL=jdbc:postgresql://127.0.0.1:55496/full_write
mvn -o -B -ntp -pl agent-standalone -am test -Dtest=FullWriteDispatchTest,ConfirmedWritesTest,RuntimePlanningTest,LocalToolsTest,FrozenFlowExecutionTest -Dsurefire.failIfNoSpecifiedTests=false
```
