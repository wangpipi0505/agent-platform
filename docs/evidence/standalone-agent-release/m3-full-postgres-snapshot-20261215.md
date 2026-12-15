# M3 full 数据库快照本机验证

2026-12-15 验证台账 14 和 A11 的 full 备份与候选恢复。源码基于 `53430f56` 的工作区加本次改动。使用 Java 21 和 PostgreSQL 16.16，独立 WSL 网络命名空间仅启用 `lo`，临时 PostgreSQL 在 `127.0.0.1:55498` 使用 SCRAM。第二轮在同一隔离方式下启用 TLS，服务只接收 TLS 连接，JDBC 与两个原生客户端均使用 `verify-full`。测试从本次签发的 full Bundle 初始化独立源库，在不同名称的空 PG 专库恢复。未使用平台数据库及正式业务端点。

| 用例 | 实测 |
| --- | --- |
| 一致性与快照回执 | 真实 `pg_export_snapshot` 和 `pg_dump` 生成 custom 归档，回执 SHA-256 可独立复算。备份过程中留有未提交的会话写入，备份后在源库提交，候选库仅有导出时已提交的会话。 |
| 状态保留 | 候选库的作业、检查点、确认与派发数据逐项相同。仍未过期的已批准记录 1 项、待审核 1 项、已登记派发 1 项、结果未知 1 项均可回读。原库保留。 |
| 绑定与损坏拒绝 | 原库作为目标、目标已有运行时 Schema、跨租户、跨签名发布、可信回执摘要错误、篡改归档，以及签名密钥已按当前信任清单吊销，均拒绝恢复。 |
| 级联失败与重试 | 在候选恢复已创建部分表时，通过临时 PostgreSQL 事件触发器注入错误。`pg_restore` 退出后候选库无 `agent_runtime` Schema。移除故障后，用同一快照、同一空候选库重试成功。 |

基础提交加新增测试时，因缺少 full 快照入口而编译失败。完成后 3 项真库测试在 SCRAM 和 SCRAM 加 TLS 两种连接方式中分别通过。原 full PostgreSQL 配置、初始化与会话定向回归 13 项通过，失败、异常和跳过均为 0。仓库契约校验通过。首轮实测发现 PostgreSQL 16 恢复侧的 Schema 过滤会跳过建 Schema 语句，已改用预检过的完整归档。该归档在导出时限定为 `agent_runtime`。

验证以候选库为出口。发布激活、现场核对及服务切换由 full 综合维护流程办理。[快照契约](../../../contracts/agent-runtime/full-postgres-snapshot.md)

同一正式签名 `um-assistant@3` 已在本机 PostgreSQL 16 通过 full CLI 的双摘要验收。以 `1951ed5e` 为基础加入快照工具和 CLI 接线后，`full backup` 返回 `BACKED_UP`，`full restore-candidate` 返回 `RESTORE_CANDIDATE_VERIFIED`。本机过程日志 `.local/m3/full-backup-cli-proof.log` 记录 `FULL_BACKUP_CLI_PASS`，验证以候选库为出口。

复验使用新建的隔离数据库。以测试进程环境传入 `AGENT_FULL_SNAPSHOT_TEST_PASSWORD`，TLS 轮次同时传入 `AGENT_FULL_SNAPSHOT_TEST_CA`。

```sh
export AGENT_FULL_SNAPSHOT_TEST=local-pg16-55498
mvn -o -B -ntp -pl agent-standalone -am test -Dtest=FullPostgresSnapshotTest -Dsurefire.failIfNoSpecifiedTests=false
```
