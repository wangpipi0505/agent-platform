# M3 full 档本机 PostgreSQL 初始化与会话状态

2026-12-15，从 M2 签收提交 `c6c52939551cbb005a920f2b219ca42b3d99a25a` 接续。使用本机 WSL 单独网络命名空间，只启用回环和 PostgreSQL 16.16，使用全新的数据库数据目录与普通数据库用户。测试数据库与现有平台隔离。

| 输入 | 结果 |
| --- | --- |
| 原签名 `um-assistant@3`，M1 归档 SHA-256 `sha256:2000a19909803253debb2f3a3cf63edb126f91e46cc18e23f1f722a01ef121b5`，`releaseId=sha256:8c8f0e13c0c54529991260b6a4deeb29ff248fbcbd55b387ebef707de5e79e14` | `full prepare` 两次均返回 `PREPARED`，`full check` 返回 `VERIFIED`。数据库保留三份迁移回执及相同的应用、发布和归档标识。 |
| 改错归档摘要并指向缺失的数据库秘密引用 | 先收到 `BUNDLE_ARCHIVE_DIGEST_MISMATCH`。专用数据库未创建运行时 Schema。 |
| 对空库执行 `full check` | 返回 `FULL_POSTGRES_SCHEMA_UNPREPARED`，复核全过程没有创建表。 |
| 两个独立连接持有者操作同一个数据库会话 | 并发重提请求得到同一 run，只有一方新建。计划决策对两侧可见，同一会话并发写入后连续事件编号无缺口。按游标 4 续读得到 5–22，最终事件为 `turn/end`。 |
| 会话检索和结果附件 | 按当前主体和会话查询返回已有结果，跨主体读计划、事件、检索和下载均返回 404。授权下载的 JSON 文本及 SHA-256 与回执一致。 |

使用 Java 21 运行 `mvn -o -B -ntp -pl agent-standalone -am verify`。基础验包 25 项、执行内核 14 项、独立运行时 51 项全部通过，零失败、异常或跳过。本组覆盖 full 会话状态和原 lite 回归，PG 迁移及租约仓储的专门故障用例见对应回执。[PG 连接与初始化](m3-full-postgres-20261215.md) · [任务与检查点仓储](m3-full-task-journal-20261215.md)

首次隔离源码快照漏带 Maven 缓存或 Schema 工件。补齐快照后，修正了测试读取 Jackson 节点的类型，重新执行完整组。成功日志位于 `.local/m3/full-session-proof-final.log`。测试过程验证的是 full 就绪材料、共享状态和事件游标。full 服务端口上的模型、任务调度、SSE 接管、写确认及双档验收按后续接线继续验证。E2 访问和变更均为零。

## 相同正式包的 full HTTP/SSE 复验

同一原签名归档初始化四份迁移后启动两个独立的 `full start` 进程，两个进程连接同一个专用 PostgreSQL 16.16。模型和工具均为回环测试桩，由宿主逐轮授予精确工具。

- 第一实例完成一次对话和用户查询。正式任务的待审批查询先生成确认计划，业务请求计数为零。第一实例停止后，宿主用同一请求号重提到第二实例，返回同一 `taskId`。第二实例收到获准用户的计划批准后仅调用一次待审批查询。其他用户批准得到 404。结果与桩返回的 21 一致。
- 第二实例从 SSE 游标 3 续接到计划批准、工具开始、工具结束、步骤完成和任务完成。两项只读工具各一次，写桩为零。两实例均校验模型连接和精确发布标识。实测日志位于 `.local/m3/full-official-local-http.log`。
- 另在真实 PostgreSQL 注入受理写入、终态事件写入失败。会话、运行、作业和事件均从同一事务回滚，再次受理和落账成功。以任务计划等待为接管点的两实例 HTTP 测试与原 lite 回归一起通过。此次 reactor 独立运行时发现 77 条，其中实跑 54 条通过，另 23 条按独立夹具条件分组运行；full 写确认、TLS 初始化和旧版仓储用例的单独实测见其各自回执。

上述对照使用确定性本机模型。随后用同一 CLI 制品、相同两份摘要及现有已授权外部 `deepseek-flash` 再跑一遍。应用、两实例、宿主、PostgreSQL 测试专库及工具桩都在本机。对话和审批查询各访问一次相应的本机桩，第一实例在计划待批时停止，第二实例在批准后续接并返回结果。SSE 保留同一任务游标。原始输出在 `.local/m3/full-official-external-model.log`，含 `FULL_OFFICIAL_HTTP_PASS`。这两轮正式包写桩计数均为零。

以同一正式包、外部 `deepseek-flash` 和独立本机测试库另跑写工具。批准计划后仍有一份待审核确认，写桩计数为零。向 `full write-submit` 提交本机签名确认单后，模拟审批 712 带原授权意图与 PG 生成的一次性派发键到达回环桩一次。再次提交计划批准，调用次数仍为一。输出位于 `.local/m3/full-official-external-write-cli.log`，含 `FULL_OFFICIAL_WRITE_CLI_PASS`。[full 写入确认与核对](m3-full-write-confirmation-20261215.md)

原签名归档在同一专用 PG 上运行 `full backup`，复验回执摘要后恢复到另一空专库，复核相同部署及签名标识。源库和活动服务未切换。输出位于 `.local/m3/full-backup-cli-proof.log`，含 `RESTORE_CANDIDATE_VERIFIED` 及 `FULL_BACKUP_CLI_PASS`。[快照和故障窗口](m3-full-postgres-snapshot-20261215.md) · [执行检查点](m3-full-execution-checkpoints-20261215.md)

M3 的规模化路由、完整 A3/A7、full 升级和运行状态切换仍按台账逐项验收。
