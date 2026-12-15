# M3 full PostgreSQL 初始化与连接回执

日期 2026-12-15。台账 14 的本机技术验证，沿用 `feature/offline-agent-release-upgrade`。本回执覆盖 PostgreSQL 装配与状态初始化，full 启动、长任务接管和两档对照有各自的验收记录。

## 部署与签名校验

部署方先提供独立、可写的 PostgreSQL 16 数据库及专用角色。首次 `full prepare` 所用角色应能在该库建 schema 和表。`postgres.host`、`database`、`user` 和 `secretRef` 必填，端口默认 `5432`。`secretRef` 沿用 `env:` 或 `file:`。TLS 默认 `verify-full`，可用 `sslRootCert` 指定由配置目录解析的本地 CA 文件，生产连接校验服务端证书和主机名。显式 `disable` 仅接受 `127.0.0.1` 或 `::1` 字面地址。驱动原因和凭据原文不出现在命令拒绝结果中。

`full prepare` 与 `full check` 先按当前信任链验证归档签名、文件校验和、`full` 档兼容性和交接的 `releaseId`、归档 SHA-256，再解析数据库配置与连接所需的秘密。初始化固定使用 `agent_runtime` schema，拒绝含其他业务 schema 或 `public` 对象的数据库。V001 部署绑定、V002 作业及副作用检查点、V003 会话和事件持久化在同一事务内提交。迁移回执保存版本和 SQL SHA-256，部署回执固定租户、App、发布及双摘要。相同归属和发布可重复初始化。旧版、缺表、历史校验异常及不同已绑定发布需要显式处理。

`full check` 在只读事务核对 schema、迁移回执和部署绑定。新建运行连接时再次确认数据库是可写主库，且迁移回执和发布绑定匹配。PostgreSQL 准备成功返回 `PREPARED`，签收数据库时返回 `VERIFIED`。这两个步骤留下独立的准备回执，由运行启动流程管理激活。

## 本机实测

在 `AgentPlatformOfflineReleaseTest` 的独立网络命名空间内启动真实 PostgreSQL 16.16。只有回环网卡，PG 进程实际监听 `127.0.0.1:55493`。每个校验用例使用新建专用数据库。测试证书仅声明 `localhost`，另有独立 `full_test` 非超管角色和数据库供会话装配复验。访问 E2 或平台数据库的次数为 0。

| 复验 | 实际结果 |
| --- | --- |
| `FullPostgresConfigTest` | 3 项通过。输入读取不解析秘密或建立连接，拒绝明文凭据、JDBC/Schema 覆盖和非回环禁用 TLS。 |
| `FullPostgresTest` | 9 项通过，包括重复初始化、两客户端并发初始化、同库二次连接、专库拒绝、误租户/应用/发布/归档拒绝、旧 schema 和迁移哈希异常拒绝、只读服务拒绝、故障回滚和真实 TLS 校验。 |
| `RuntimeInstallerTest` | 13 项通过，包括同一签名归档通过 full 校验、缺交接摘要、错 SHA、错 releaseId 以及当前信任已吊销时拒绝。 |

并发用例把数据库默认事务隔离级别设为 `repeatable read`。两个准备连接仍顺序完成，只写出一份部署回执和三条迁移回执。故障用例在 V001 部署表已经执行后，于后续 `CREATE TABLE` 注入真实 PostgreSQL 错误。整个 `agent_runtime` schema 回滚，撤销测试故障后重试成功。TLS 用例通过 `pg_stat_ssl` 确认启用了 TLS，复用同一证书但改用不匹配的 IP 地址时拒绝，证书文件缺失时同样拒绝。错误结果未暴露地址和测试 SQL 细节。

```text
mvn -o -B -ntp -pl agent-standalone -am test -Dtest=FullPostgresConfigTest,FullPostgresTest,RuntimeInstallerTest -Dsurefire.failIfNoSpecifiedTests=false
node scripts/verify-contracts.mjs
```

共 25 项通过，零失败、异常或跳过，Maven reactor 成功，契约检查通过。本机脚本 `.local/m3/verify-full-postgres.sh` 启动独立测试库，原始回执为 `.local/m3/full-postgres-ready.log`。保留首次合并会话测试快照的夹具类型错误，原始输出见 `.local/m3/full-postgres-local-retry.log`，会话修复和复跑由相应回执记录。
