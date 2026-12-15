# M3 full 执行检查点

2026-12-15 在 `2da50f4a` 的工作区加本次改动验证台账 14。Java 21 运行于本机 WSL 的专用网络命名空间，只有 `lo`。真实 PostgreSQL 16.16 位于 `127.0.0.1:55495/full_execution`，模型由确定性测试端口驱动，只读 HTTP 工具使用本机回环服务器。

| 验收项 | 实测结果 |
| --- | --- |
| 续跑 | 首个实例完成模型第 0 轮和一次真实回环 HTTP 读取，在后续模型回答前模拟进程退出。PG 租约到期后第二个实例接管，复用第 0 轮与读取结果，仅执行缺失的第 1 轮。同一任务再读已落账结果，累计模型第 0 轮与第 1 轮各调用一次，HTTP 读取一次。 |
| 内容与授权绑定 | 标准运行与续跑使用同一 PG 提交后的工具结果，对话中的 JSON 字符串逐字相同。授权过期、模型绑定摘要变化、输入变化、发布作用域不同或旧租约仍在运行时，读取拒绝且呼叫计数无增长。 |
| 图容错边界 | 为已冻结 LLM 节点配置默认值容错，在旧租约下执行仍返回 `FULL_TASK_LEASE_LOST`，模型端口未调用。 |
| 写入边界 | 使用 full 检查点上下文执行写工具时，缺少专用已确认写入适配器返回 `FULL_WRITE_ADAPTER_REQUIRED`。原 Lite 上下文仍进入既有确认写路径。 |

自动化覆盖共 **22 项**。新增真 PG 执行用例 3 项、共享冻结流程 7 项、Lite 计划、HTTP、工具及写确认回归 12 项。失败、异常和跳过均为 0。从基础提交单独编译新增测试时，因缺少 full 执行检查点而失败。

此回执覆盖运行时执行器的可调用接口。受保护 HTTP 作业接线和 full 已确认写入适配器仍待 M3 整体联调。流程的并行汇合决策仍由现有图内核运行，本次检查点覆盖模型轮次和同步只读 HTTP 结果。相关数据库状态转换见[作业与检查点契约](../../../contracts/agent-runtime/full-task-journal.md)。

```sh
export AGENT_FULL_EXECUTION_TEST_JDBC_URL=jdbc:postgresql://127.0.0.1:55495/full_execution
mvn -o -B -ntp -pl agent-standalone -am test -Dtest=FullExecutionCheckpointsTest,FrozenFlowExecutionTest,LocalToolsTest,ConfirmedWritesTest,RuntimeHttpTest,RuntimePlanningTest -Dsurefire.failIfNoSpecifiedTests=false
```
