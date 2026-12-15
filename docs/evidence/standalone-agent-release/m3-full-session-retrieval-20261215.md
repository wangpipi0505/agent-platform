# M3 full 会话检索本机验证

2026-12-15 验证台账 15 的 full 会话内检索。Java 21 和 PostgreSQL 16.16 运行在本机 WSL 的独立网络命名空间，只有 `lo`。测试库为 `127.0.0.1:55497/full_retrieval`，沿用当前 full 迁移和会话事件主键。[会话资产契约](../../../contracts/agent-runtime/session-assets.md)

| 验收项 | 实测 |
| --- | --- |
| PostgreSQL 深度及索引 | 构造六组共 10 万条同库事件。full 读到超过 Lite 200 条窗口的记录。最近 8192 个事件或其中最近 2048 条可见消息之外的记录不返回。使用实际检索 SQL 的 `EXPLAIN ANALYZE` 验证 `runtime_event_pkey`，一次取得 8192 个事件的元数据，再以 2048 次单行主键查找读取候选消息。 |
| 输入及返回预算 | 匹配采用字面文本，覆盖中英文混合及英文大小写。超 128 KiB 的消息 JSON 跳过。小于该限额的长消息可命中尾部文本。大量需要 JSON 转义的命中项仍保持 16 KiB 数据对象上限、单项 384 字符上限和倒序顺序。 |
| 作用域与并发 | 用户大小写不符、其他用户、跨租户、跨应用、过期会话、借用其他会话的 run、公开入口直访任务内部会话均返回 404。匹配任务内部运行可以查询。两个实例同时发起 24 次检索，各自只返回所属会话内容。会话到期后，后续检索返回 404，另一用户仍可正常查询。 |
| Lite 回归 | 原 SQLite 最近 200 条可见消息口径及任务会话、跨用户、过期和附件行为回归。 |

本轮部署能力为已核验会话内的 PostgreSQL 字面读取。跨会话共享、向量检索及外部检索连接未启用。无需追加迁移。

基础提交加新增测试时，因缺少 full 检索窗口和查询定义而编译失败。最终真 PG 3 项、原 SQLite 回归 4 项通过，失败、异常和跳过均为 0。契约校验通过。复验使用本机专用库并通过环境提供测试密码 `AGENT_FULL_RETRIEVAL_TEST_PASSWORD`。

```sh
export AGENT_FULL_RETRIEVAL_TEST=local-pg16-55497
mvn -o -B -ntp -pl agent-standalone -am test -Dtest=FullSessionRetrievalPostgresTest,LocalSessionAssetsTest -Dsurefire.failIfNoSpecifiedTests=false
```
