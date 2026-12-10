# C-02 一次性嵌入短票复测（2026-12-11）

本机 18080 的 dev-hmac 网关按实际协议通过一次性判据。测试文档的 GET 出票与实现不符。平台由宿主后端使用 **POST /embed/ticket** 出票，GET 实测 401。现场使用 UM 测试接入档案，尚未在正式 IAM 或 GSA 宿主复走。此前同票可复用的结果保留为[修复前记录](../V-retest/C-ticket/probe.json)。

| 编号 | 操作 | 期望和实测 | 证据 |
| --- | --- | --- | --- |
| C-02a | 出票、读取应用输入契约、立即重放、重新出票再读 | 200、200、401 INTEGRATION_TICKET_EXPIRED、新票可读 200。出票 no-store，300 秒是有效期上限 | [脱敏响应与 traceId](probe.json) |
| C-02b | 分别用新票访问管理面和不允许的来源 | 均 403，来源拒绝码 INTEGRATION_SOURCE_NOT_ALLOWED | [现场脚本](probe.ps1)及同一响应记录 |
| C-02c | 同票六路并发、再串行重放、另发新票 | 修复前六路成功。修复后仅一次到达模拟业务服务，其他均 401，新票成功 | [网关测试](../../../platform-gateway/src/test/java/cn/agentplatform/gateway/IntegrationHostTicketTest.java)、[日志摘录](verification.txt) |
| C-02d | Chrome 恢复旧会话并检查每个请求使用的票 | 修复前五次请求仅两张票，修复后逐次取票。SDK 的 17 项浏览器检查均通过 | [浏览器夹具摘要](sdk.json) |
| C-02e | 旧票已用后重启网关，在有效期内再用 | 约 8 秒完成重启及复查，旧票 401，新票 200 | [重启前后 PID、时间与响应](restart.json) |
| C-02f | 同请求模拟 MVC 异步二次分派，再从新请求重放 | 同一请求同一票据允许恢复，独立重放 401 | 网关测试 asyncRedispatchKeepsTheOriginalConsumption |
| C-02g | Chrome 挂载 UM 实际组件，恢复三轮历史 | 9 次 AP 出票，9 次读取均 200，会话小计输入 60、输出 145 | [截图](restore.png)、[请求摘要](restore.json)、[脚本](restore.mjs) |

C-02g 在 UM 的 18071 开发源单独挂载 UserAssistant.vue，经 UM 的 SDK 代理加载实际脚本。测试中继在浏览器测试进程中代理宿主出票请求，每次均向真实 AP 出票。未改验证码设置、未写业务数据，未复验 UM 账号登录和宿主后端出票。复跑时从仓库根目录将本机测试档案凭据通过标准输入交给 node docs/evidence/V-C02/restore.mjs，勿写入命令行或日志。

C-02e 在合入登录成功审计前完成。最终网关包另复跑 C-02a、b、g。现有嵌入事件流直接转发，异步二次分派使用同一请求对象模拟。独立 SSE 重连仍需新票。

## 使用与部署

[网关](../../../platform-gateway/src/main/java/cn/agentplatform/gateway/infra/SingleUseIntegrationTickets.java)在验签后、业务转发前核销进入代理的集成 Bearer 短票。同一外部请求内的 IAM 元数据查询和服务换票共用一次核销。直接 ApiKey 调用、用户登录票不改变。进入核销后，即使后续业务失败，下一请求也须重新出票。写操作重试仍须遵守原业务幂等约束。

[迁移 V2](../../../platform-gateway/src/main/resources/db/migration/V2__single_use_integration_ticket.sql)仅新增网关表与过期索引。数据库以签发方和 jti 的摘要唯一约束裁决并发，按数据库时钟拒绝过期票，每次顺带清理至多 64 行过期记录。核销存储不可用返回 503。未保存原票。多网关需共用同一数据库并全部升级，旧网关仍能接受重放。

宿主的 ticket() 必须逐次向后端出票，不能缓存。请刷新旧版 assistant.js，特别是恢复历史会话的页面。限流启用时，出票和代理分别计数。旧浏览器 SDK 和缓存短票的第三方客户端需同步升级。

本机已核实原 gateway 仅有 V1，备份旧包、WebApp SDK 与网关 schema 到本机受忽略的 .local/vc02-backup，未提交备份。独立打包后沿用原网关启动环境重启，Flyway V2 成功，健康检查 200。日志在 .local/vc02-package3.log 和 .local/vc02-service.log。包摘要见验证摘录。仅本机升级，未对外部署。

## 复跑

使用 JDK 21、独立空 PostgreSQL 测试库和仓库测试配置，设置 AGENT_DB_URL（含 currentSchema=gateway）、AGENT_DB_USER、AGENT_DB_PASSWORD。测试使用真实数据库与模拟下游。以下定向回归为网关 37 项、前端 32 项、类型检查和 SDK 浏览器检查。不能据此认定全仓回归通过。

~~~powershell
mvn.cmd -o "-Dmaven.repo.local=$HOME/.m2" -pl platform-gateway -am test "-Dtest=IntegrationHostTicketTest,IntegrationRateLimitTest,IntegrationSecurityTest,LocalLoginLimitTest,LocalAuthenticationTest" "-Dsurefire.failIfNoSpecifiedTests=false"
cd web
npx vitest run tests/quick-build.test.ts tests/quick-build-wizard.test.ts tests/assistant-run-usage.test.ts tests/assistant-host-events.test.ts tests/assistant-experience-policy.test.ts
npx vue-tsc --noEmit
npx vite build --config assistant.js/vite.config.ts
$env:ASSISTANT_EVIDENCE_DIR="$env:TEMP/vc02-sdk"
node tests/assistant-sdk-split-check.mjs
~~~

现场探针从仓库根目录执行 docs/evidence/V-C02/probe.ps1，依赖本机已有的 UM 测试档案及当前 Windows 用户加密的凭据。仅输出状态、错误码、缓存策略和追踪标识等非凭据字段。
