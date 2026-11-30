# R-54 开发复测

门户运行详情、事件与语义回执是三条 GET。运行票绑定 appCode 与 runId，主体来自已验证的门户授权。运行记录面板对门户主体使用现有本人会话入口的精简运行记录投影。引擎按运行、会话、当前应用范围和授权主体复核。列表只含运行号、状态与时间。失败详情返回已有原因码，不返回内部异常原文、输入或快照。

| 测试 | 开发复测 |
| --- | --- |
| a 创建到发布预检 | Chrome 实际操作 6 步。保存后直接进入新应用的发布预检页。 |
| b 已失败运行详情 | 隔离 PostgreSQL 返回 SYS-MODEL-503。读取事件按游标续读，只返回生命周期字段。网关 HTTP 测试覆盖三条路径和重复选择器，数据库测试覆盖跨主体、跨应用和撤权后拒绝。 |
| c 注册技能到详情 | Chrome 实际操作 7 步。登记后进入对应技能草稿详情。 |
| 前端回归 | Vitest 83 个文件、638 例通过，vue-tsc 与三个生产构建通过。 |

a/c 使用浏览器演示夹具。网关 HTTP 测试使用项目签票夹具，数据库用例在独立 PostgreSQL 16 上运行。E2 实际失败详情计步与 A/C 复跑仍待验收环境取证。

本轮新增门户路由测试在改造前失败。网关完整回归随后发现公共动作与原管理运行观察动作冲突，区分动作后通过。

复测命令

```powershell
mvn.cmd -o -pl engine-runtime,platform-gateway -am '-Dtest=PortalRunReadRoutesTest,PortalChatRunReadsPostgresTest,GatewayIamPortalHttpTest,ServiceAuthorizationTest,IntegrationPolicyTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
npm.cmd test -- --maxWorkers=2
npm.cmd run build
node docs/evidence/2026-11-30-R-54/pf02.cjs
```

PostgreSQL 用例使用 R55_ISOLATED_DB=true 和专用的 AGENT_DB_URL、AGENT_DB_USER、AGENT_DB_PASSWORD。浏览器脚本默认使用本机 25254 的演示站点。E2 使用 PF02_ORIGIN、PF02_CONSOLE_PATH、PF02_PORTAL_TICKET 和已失败本人运行的 PF02_FAILED_RUN_ID、PF02_FAILED_APP、PF02_FAILURE_CODE。

[逐步转录](pf02-local.json) · [计步脚本](pf02.cjs)
