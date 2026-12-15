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
