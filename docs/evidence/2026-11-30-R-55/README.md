# R-55 发布数据门禁开发复测

V130 建立发布授权、审计和作用域内的生效记录。门户查询与决策使用独立路由。提交发布先查精确 APP 授权，并在提交事务中以同一范围锁再次判定。部署检查与严格启动使用独立 PLATFORM 决策。决策主键 是已验租户、范围和部署配置中的策略版本。证据清单从可信只读挂载读取，状态响应保留完整摘要供部署检查比较。

| 判据 | 隔离复测结果 |
| --- | --- |
| 无记录 | NO_RECORD，发布检查返回 409 |
| 有效记录 | RELEASABLE，并读回决策人、有效期及十二位摘要 |
| 过期 | EXPIRED |
| 修改清单一个字节 | DIGEST_MISMATCH，事务回滚后审计仍存在 |
| 能力约束 | OPERATOR 无能力返回 403。显式配置 release.authorize 后可写，记录原主体 |
| 同摘要重放 | 仍返回原决策 ID，仅一行 ACTIVE |
| 撤销 | 下一次判定即以 REVOKED 拒绝，旧接受请求无法恢复已撤销记录 |

路由测试在改造前失败。完成后的联合后端回归包含 GatewayIamPortalHttpTest、IntegrationPolicyTest、ServiceAuthorizationTest 和 R-54/R-55 用例，共 58 例通过。PostgreSQL 两次 Flyway 执行，第二次零迁移。独立实例验证了有决策时回退拒绝、无决策时回退成功及迁移 SQL 可再次执行。PowerShell 检查使用本地夹具覆盖 LEGACY 放行、DATA 放行、摘要不同和立即撤销。43 个 Kubernetes 对象通过离线结构校验。E2 发布门禁仍待核对。

```powershell
mvn.cmd -o -pl app-management,platform-gateway,engine-runtime,authority-service -am '-Dtest=ReleaseGatePostgresTest,PortalChatRunReadsPostgresTest,PortalRunReadRoutesTest,ReleaseGateRoutesTest,GatewayIamPortalHttpTest,IntegrationPolicyTest,ServiceAuthorizationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
python deploy/validate.py
```

PostgreSQL 用例显式设置 R55_ISOLATED_DB=true，并连接本轮专用实例。V130 启用前可使用事务式回退脚本。正式决策写入后的回退采用备份恢复并保留已产生的审计。

[回退 SQL](rollback-v130.sql)
