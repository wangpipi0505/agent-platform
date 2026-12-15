# 台账 22 · DOCX 正式写入的独立操作确认

## 范围与执行约定

验证在本机进行。Engine 使用 Windows PostgreSQL 16.15 专库 `agent_platform_iam_docx_approval_v12`，测试通过回环签发器交换并校验服务票据。测试的文档出站由计数夹具代替，另外复用正式 Engine 授权、运行、租约领取、确认、执行授权与回执回写入口。原测试库的 V226 校验和与当前候选不一致，本轮在新库按当前迁移完整初始化。

| 环节 | 约定 |
| --- | --- |
| 待确认 | Skill 返回已登记的调用、合同 SHA-256、参数 SHA-256、确认角色、`SINGLE_STEP` 模式、`STANDARD` 风险及固定业务意图字段。Engine 核对当前运行授权和节点租约，将确认绑定到原调用与旧尝试，调用留在 `REGISTERED`，并记录受保护的节点、尝试、检查点和事件。 |
| 审核 | `GET /admin/confirmation-center/document-writes?appCode=…` 按确切应用读取。POST 在该路径下追加 `/{runId}/{nodeId}`，同样要求 `appCode`，提交 `requestId`、`approved` 和 `snapshotDigest`。租户管理员通过正常角色管理把 `APPROVER` 授给明确的 App。门户实时核验独立的 `agent.document.approve` 范围，拒绝发起人自批、跨租户、跨应用及快照变化。审核人只写独立决定。 |
| 恢复 | 调度器使用原运行的当前委托核验，消费同一份决定和其冻结检查点。批准才允许发起新尝试并沿用原调用、原精确合同、原参数与原业务意图。复用执行授权键、独立业务幂等键和唯一出站许可。 |
| 拒绝与过期 | 等待窗口上限 15 分钟，并在原运行委托到期前留出 10 秒用于落账。可继续核验原委托时，调度器以受保护事务关闭被拒绝或已过期的确认与调用。若原委托失效，派发保持关闭。 |
| 结果未知 | 同一调用只读取原回执。查证仍未知时保留业务幂等事实，节点返回 `WRITE_OUTCOME_UNKNOWN`。 |
| 管理台 | 「操作确认」标签页从 `/admin/approvals` 加载存量待办，按已授权 App 加载 DOCX 待办，显示经过现有脱敏规则处理的参数。 |

## 定向复验

```powershell
mvn -B -ntp -pl engine-runtime,app-management,platform-gateway -am -Dtest=DocumentWriteApprovalPostgresTest,PlatformRoleStorageTest -Dsurefire.failIfNoSpecifiedTests=false package
npm --prefix web run test -- --run tests/asset-pages.test.ts tests/live-approval-api.test.ts
npm --prefix web run build
node scripts/verify-routes.mjs
```

Engine 真实 PostgreSQL 定向 4 项通过，失败、异常及跳过均为 0。覆盖批准前零出站与零事实读取、原调用使用新尝试、独立审核权限、拒绝及过期、结果未知时只查原回执。批准后的业务动作恰好 1 次，并在同一调用上核对两种不同的执行和业务幂等键。

App 真实 PostgreSQL 定向 5 项通过，覆盖角色授权、拒绝空应用范围、普通运维人员无授权、跨租户隔离、实时回收与审计。原角色页用例为动态测试页补上 V131 已要求的 `BUILDER` 页角色声明，保留原断言。前端定向测试 15 项通过，生产构建通过，路由目录缺失项为 0。

## 本机正式 IAM 联合走查

在 WSL 本机隔离候选内启动 App、Engine、Gateway、Authority、Skill、PostgreSQL、MinIO 和 doc-toolkit。App 的 V133 在该专库迁移，正常角色授予接口为 `docx-approver` 单独授予 `docx_write_pilot_b6a79a`。工具选择沿用已发布 App 继承策略，在计划步骤上冻结精确工具引用。

| 核对项 | 实测 |
| --- | --- |
| 发布及评测 | `docx_write_pilot_b6a79a@1` 正常发布，`er_33595a2f-e894-484e-a09f-63f7337cb29c` 为 ACCEPTED。固化技能 `doc_docx_write@2`、版本 ID 18、合同 SHA-256 `de167a309b5bf457611eba4d5d9a848661162de1f3553b2bd6ce27132ee1ba6d`。 |
| 权限与审核 | `task-4060685151dc47909438` 首次提交后 call 3 为 `REGISTERED`，无文件。另一主体提交确认 HTTP 403，错误快照摘要 HTTP 409，均保留待办。独立主体批准后重提同一决定得到去重回执。 |
| 同一调用恢复 | 源运行 `r_5c5f2707e2e84ad9aafbad0b1ef0b21a` 的 call 3 由尝试 10 停候、尝试 11 获派发权，审核、执行授权及执行事实同一逻辑调用。任务、调用和事实均为 `SUCCEEDED`。文档服务回执库只存在 1 条写入回执，与下载文件的摘要和字节数一致。 |
| 超时 | `task-9e83b2e2027d401e8d5c` 保持原 attempt 9 和 call 2，由调度器关闭为 `APPROVAL_TIMEOUT`。执行授权时间与 Skill 执行事实均为空。 |
| 归档与下载 | `art_082b6174d79712c2482f8217d923cb31` 从平台下载 HTTP 200，DOCX MIME、扩展名和正文金句均核对通过。另一主体 HTTP 404。文件 36,620 字节，SHA-256 `72ca011ba849a44571d43b5cb90dea4fa55904026e03c422a3b318308608db48`。 |

候选包摘要为 Engine `175cad9f170be922fc4f898cee0aace6bc0ba2937036d6048a6e170fa4bacd31`、Gateway `9b4ac0e5c15479d776cf49b8d529306b22eb6bb82c86d2aeb60757a962f91e31`、App `5729d57b5264b3e644f8dbffa1eec09ecea616d0ba382497ee903ea627753e22`、Authority `57fe9f5ceffbfce530f0935eec1cfb4e85678931ed042c23568bc659abb6b5c0`、Skill `b20a081b6a9516f185457437fc7179b7769f9ef767fc2c42e1e66aab715093a1`。
