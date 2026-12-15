# M2 事项 06 本机平台非回归复验

2026-12-15。本机验证覆盖内核提取的黄金轨迹和平台定向回归。两侧黄金轨迹一致，已复验范围内新增失败、异常和跳过均为 0。A10 的 U01–U18 连同真实环境的完整平台签收仍待 M5 按卡执行。此前的 93 项回执保存在 [内核提取首次复验](m2-core-preflight-20261215.md)。

## 对照对象和实际环境

- 平台对照基线 `79f02f09` 已包含 U 批签认提交 `6f787bbc`。候选平台快照为 `ea3618df`，附本轮 `BundleVerifier.java` 的工作区版本，文件 SHA-256 为 `0154d884f5a09c7f9b2a2ca8cfc4cdae3092f7eb1977c5614bc15b3003496946`。该快照覆盖平台适配入口和已提取的内核。独立运行时剩余功能以各自的 M2 回执和最终候选提交验证。
- 后端两侧由归档分别生成临时源码。每次启动新的 WSL 私有网络命名空间和专用数据目录，使用本地回环上的 PostgreSQL 16.16、Redis 8.8.0 和 MinIO `RELEASE.2025-10-15T17-29-55Z`，JDK 21.0.13.1。平台两侧均实际执行模型服务和运行时迁移。Windows 网关复跑用本机 JDK 21.0.12.8 和回环 HTTP 夹具。各组测试模型和工具均使用夹具，E2 访问次数为 0。
- `6f787bbc`、`79f02f09`、`ea3618df` 的 `web` Git 树均为 `873d0827a42f3b10959369056e5bfc564c143729`。候选 Vitest 实际重跑，旧侧复用相同命令的原始 [质量基线](quality-execution-20261215.md#34-实际回执)。
- 平台生产入口 `FlowDriver` 和 `RunService` 经 `AgentDriver` 调用。`AgentEngine.runTurn` 在生产源码中的调用点为 0，黄金轨迹由影子测试直接调用。独立的 `NEXT_TURN` 入队和认领依旧属于该影子验证，正式聊天由 `ChatSessions` 的事务管理 turn 边界。

## 复验结果

| 范围 | 基线 | 本轮候选 | 说明 |
| --- | --- | --- | --- |
| App 管理 | 46 项通过 | 46 项通过 | 两侧实际运行，覆盖版本钉住、发布事务、评测摘要、冻结来源及导出控制器。 |
| Engine 运行时 | 106 项通过 | 106 项通过 | 两侧实际运行，此前 93 项全部重跑，另执行 13 项 `RunSchedulerReviewPostgresTest`。覆盖租约、发布受理、工具幂等、审批调度、会话快照、规划、子智能体、SSE 和行为旁路。 |
| Engine TraceStore | 36 项通过 | 36 项通过 | 用 U02 原四个测试类两侧追加复验，独立于上一行，零失败、异常和跳过。 |
| Monitor | 7 项通过 | 7 项通过 | 两侧实际运行评测摘要用例。App、Engine、Monitor 各侧共 159 项，零失败、异常和跳过。 |
| Skill | 101 项，98 通过、2 失败、1 异常 | 101 项，98 通过、2 失败、1 异常 | 两侧独立重跑，按相同顺序配置本机测试签发模式。`ServiceTicketsTest` 6、`ArtifactHandoverDeclarationTest` 10、`AlgorithmExecutionPostgresTest` 29 项全部通过。旧失败和异常见下文。 |
| Windows 发布运行和门户 SSE | 71 项通过，沿用首次复验 | 71 项通过，本轮实际复跑 | `GatewayPublishedRunProxyTest` 33、`PortalRunEventsSseLifecycleTest` 38，零失败、异常和跳过。 |
| 网关 IAM、降级和本地认证 | 42 项通过 | 42 项通过 | 两侧各自使用真实本机 PG，`GatewayIamPortalHttpTest` 36、`PortalSessionDegradeTest` 4、`LocalAuthenticationTest` 2。额外的旧 `PortalSessionHttpTest` 各侧均为 1 失败、7 异常、零跳过。 |
| Vitest | 811 项，808 通过、3 失败，沿用质量基线 | 811 项，808 通过、3 失败，本轮实际复跑 | 失败的用例和原基线一致。候选三端 TypeScript 和生产构建全部成功。 |
| 本机浏览器 | 参考历史 U09 走查 | 6 项通过 | Playwright 实测 mock 管理端的应用、运行、任务页，各用 1440×900、1280×800。应用壳可见，无整页纵向滚动、横向溢出或滚动条占宽。 |

### 黄金轨迹

两侧在临时源码的同一现有 `AgentEngineShadowTest` 中加上同一份观测投影。保留原断言，以固定模型与工具记录事件、工具调用及回执配对、结果、结束原因和输入消费。生成的时间与内部标识从投影中归一化。三个 `A10_TRACE` 投影逐行一致。

| 用例 | 事件顺序 | 出站、结果与持久终态 |
| --- | --- | --- |
| 完成 | `inbox/enqueue → turn/start → request/header → request/context → tool/call → tool/result → request/header → request/context → turn/end → inbox/consume` | 模型 2 次，`lookup` 1 次，调用与回执编号一致，回执值 `42`，终态 `completed`，回复 `shadow-done`，输入已消费。 |
| 取消 | `inbox/enqueue → turn/end` | 模型和工具均 0 次，终态 `aborted`，保留输入。 |
| 中断 | `inbox/enqueue → turn/start → request/header → request/context → turn/end` | 模型尝试 1 次并失败，工具 0 次，终态 `interrupted`，保留输入。 |

### 平台共用工具轮次规则开关与本机退回

平台配置 `agent.engine.shared-tool-round-progress-enabled` 通过启动环境变量 `AGENT_ENGINE_SHARED_TOOL_ROUND_PROGRESS_ENABLED` 设置，默认 `false`。当前试点切换的范围是 `AgentDriver` 的连续工具调用无进展判定。`true` 使用 `agent-execution-core` 的规则，`false` 或省略使用提取前的平台判定。`AgentDriver` 在每次调用开始选择一条判定路径。模型、工具、授权、租约、输出事件和结果提交都通过平台现有适配器执行一次，异常沿同一次执行的既有错误路径收口。完整 `AgentEngine` 的启用仍需独立评审。

在本机受控候选节点设置 `true` 后重启，查启动日志 `Platform tool-round progress rule=shared`。退回时将设置改为 `false` 后重启，查 `Platform tool-round progress rule=legacy`。重启前按平台现有调度器排空流程收口在途工作。需要恢复上一平台制品时，按平台发布记录复位制品和配置，随后检查服务健康、数据库迁移和运行受理。本次规则切换无需数据库迁移。

行为复验使用同一组固定桩和本机 PostgreSQL，分别新建未设置、`true` 和显式 `false` 的 Spring 装配。三种配置的完成轨迹均与上表一致，工具只受理一次，重查命中原先的权威回执。另一组验证三个模型应答使用不同调用 ID、相同工具和参数，在第三轮抛出 `NO_PROGRESS`，每种配置均为 3 次模型调用及 2 次工具派发。Red 轮只载入新断言时 10 项中 3 项因开关未装配而失败。Green 轮共 44 项通过，含租约调度、SSE、快照和跨次副作用幂等，零失败、异常或跳过。补充执行记录位于 `.local/m2/a10-switch-{red,green}.log`。

在同一个本机隔离的 PostgreSQL 和 Redis 上顺序启动四次真实 `engine-runtime` 进程，分别是候选默认、候选开启、候选关闭及恢复上一平台制品 `79f02f09`。四次 `/actuator/health` 均返回 `UP`，`V243` 均保留 `success=t`。候选三次启动分别报告 `legacy`、`shared`、`legacy`。上一制品归档 SHA-256 为 `3ba1382b0c7f3a10be38de433fa6ad7c698aa553faeec67ff26455d580ff1b4a`，候选归档为 `7f89f3679a6df33b0942232afb82ade776b838137a6bbd1619e6627725361c05`。测试归档由 `mvn -o -B -ntp -pl engine-runtime -am -DskipTests package` 在本机源码快照各自构建，候选包含本节开关及已列出的 Bundle 校验改动。启动记录位于 `.local/m2/a10-switch-artifacts.log` 和 `a10-switch-boot-*.log`。实际模型及工具派发数量由上述固定桩行为回执核对。

### 逐项登记的基线问题

- 技能对账 `ReconciliationProofTest.ordinaryHttp404And5xxRemainUnknown` 两侧均预期 `UNKNOWN`、获得 `null`。`ArtifactPersistenceTest.processOutputStorageFailureCompensatesOnlyNewObjects` 两侧均有同一部分失败补偿断言。`ArtifactPersistenceTest.processOutputPersistsBinaryWithExecutionOwnership` 两侧均在同一输出持久化断言报异常。保留既有用例和结果，后续夹具处理沿用 [质量专项](quality-execution-20261215.md#34-实际回执)。
- 旧网关 `PortalSessionHttpTest` 的 8 个失败或异常方法及错误逐行相同。`installationRejectsReplacedAndSecondarySessionHandlerAndWrongOrDuplicateRegistration` 的 `[replacement]` 断言失败。其余 7 个方法在启动夹具时出错，其中旧非 IAM 装配缺少 `PlatformAccessClient`。正式 IAM 路由、降级和本地认证的 42 项全部通过。
- 前端 `chat-session-restore.test.ts` 两项关于固定版本及原运行恢复、仅取消原运行的 `busy` 状态断言失败。`semantic-product-mounts.test.ts` 一项需要相邻项目的 `ReleaseHubView.vue`，本机工作区缺该材料。旧侧同一批次已有三条相同失败。

## U 批复跑边界

仓库 `scripts/e2e/run-all.mjs` 执行 M5-3 的八条 API 场景。U 批历史回执分别位于 `docs/evidence/2026-12-09-U01` 至 `2026-12-09-U17`，U18 位于 `docs/evidence/2026-12-10-阶段三UI走查-处置/U18-README.md`。本轮未找到覆盖这些卡片原有输入与指标的统一脚本，逐卡签收沿用签认单的场景和证据要求。

U02 三个判据已在本机按原卡口径复验。真实 Flyway 空库初始化在两侧均记录 `V243 success=t`。另在各自专用基准库用 `V200` 建表，载入 200 个合成运行的 12,000 条工具调用。`bench-run-7` 查询应用 `V243` 前均选顺序扫描，过滤 11,940 行并返回 60 行。连续执行两次 `V243` 成功，第二次报告索引已存在，同一查询均使用 `idx_tool_call_run` 并返回相同的 60 行。该次测量基线由 0.640 ms 降至 0.090 ms，候选由 0.708 ms 降至 0.093 ms，供核对执行计划。四个 Trace/Store 测试类两侧各 36 项通过，当中 `CrossServiceTraceTest` 由历史回执的 2 项增至两侧各 3 项。[U02 原验收口径](../2026-12-09-U02/README.md)

| 范围 | 本轮现有证据 | 仍需按卡复跑 |
| --- | --- | --- |
| U01–U04 | 真实本地 PG 上的版本/评测、发布受理、网关签发和旧权限拒绝，以及前端快建自动化。U02 的迁移、重放、基准计划和 TraceStore 已定向复验。 | U01 的三条真实评测及慢模型输入，U03 的完整已发布 API 走查，U04 的真实浏览器建稿和发布链。 |
| U05–U11 | 编辑、调试、SchemaForm、会话布局、模板和路由的前端定向用例。应用、运行、任务页各通过两种尺寸的 mock 浏览器检查。 | U05–U08 的画布及拖拽，U09 整套页面，U10 真发布链，U11 页面视觉走查。 |
| U12–U18 | 前端主题、角色矩阵、审计、用量、语义挂载，以及网关 IAM、门户 SSE、认证与降级用例。本节已列出语义挂载和旧门户夹具缺口。 | U12 实际功能写入与性能，U13 主题素材和租户联动，U14 双角色现场，U15 全时段审计，U16 跨工程挂载，U17 提供商与实际库指标，U18 真实门户和凭据映射走查。 |

## 执行命令和原始记录

以下 Maven 命令在各自临时源码和本机隔离测试服务内运行，全部使用缓存依赖。Windows 纯 HTTP 网关组排除 DataSource 和 Flyway 自动配置。有 PG 的 IAM 组装配真实测试源，且保留原夹具测试。

```text
mvn -o -B -ntp -fae -pl app-management,engine-runtime,monitor -am -Dtest=RunSchedulerTimingTest,RunSchedulerPostgresTest,RunSchedulerReviewPostgresTest,BusinessIdempotencyAcrossCallsTest,RunAdmissionBoundaryPostgresTest,RuntimeStreamTest,CapabilityRunSnapshotTest,FreshReadTest,FixedAccountCountsTest,ChunkBusRedisTest,AgentReceiptLostRecoveryGateTest,PlanModeTest,AgentEngineShadowTest,AgentLoopBudgetPostgresTest,ActionPlanPostgresTest,SubagentPlanningTest,PlansApiTest,BundleExportControllerTest,FrozenBundleSourceTest,ReleasePinsTest,PublishPinTest,PublishTransactionTest,EvaluationSemanticDigestTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.runOrder=reversealphabetical -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
mvn -o -B -ntp -fae -pl engine-runtime -am -Dtest=TracePostgresTest,CrossServiceTraceTest,CompactionStoreTest,SessionStoreContractTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.runOrder=reversealphabetical -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
mvn -o -B -ntp -fae -pl engine-runtime -am -Dtest=AgentEngineShadowTest,AgentLoopBudgetPostgresTest,RunSchedulerPostgresTest,RuntimeStreamTest,CapabilityRunSnapshotTest,BusinessIdempotencyAcrossCallsTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.runOrder=reversealphabetical -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
mvn -o -B -ntp -fae -pl skill-registry -am -Dtest=ServiceTicketsTest,ArtifactHandoverDeclarationTest,ArtifactPersistenceTest,ReconciliationProofTest,AlgorithmExecutionPostgresTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.runOrder=reversealphabetical -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
mvn -o -B -ntp -pl platform-gateway -am -Dtest=GatewayPublishedRunProxyTest,PortalRunEventsSseLifecycleTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.timeout=600 test
mvn -o -B -ntp -fae -pl platform-gateway -am -Dtest=LocalAuthenticationTest,PortalSessionDegradeTest,PortalSessionHttpTest,GatewayIamPortalHttpTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.runOrder=reversealphabetical -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
npm --prefix web run test -- --maxWorkers=4 --testTimeout=15000
npm --prefix web run build
```

本机原始日志在检出目录的 `.local/m2/`。`a10-platform-{base,candidate}.log` 含两侧黄金投影及模块摘要，`a10-u02-{base,candidate}.log` 含工具调用执行计划及 TraceStore 结果，`a10-skill-{base,candidate}.log` 和 `a10-gateway-iam-pg-{base,candidate}.log` 含上述失败与异常。候选网关、前端和浏览器分别见 `a10-gateway-current.log`、`a10-web-current.log`、`a10-web-build.log`、`a10-browser.log`。旧侧 Windows 网关和 Vitest 原始记录留在 `.local/m1-baseline/` 的 `q34-gateway-windows-clean-fork.log` 和 `q34-web-baseline-comparable.log`。
