# M2 质量专项 32–34 同行复核

2026-12-15。本机复核工作树为 `feature/offline-agent-release-upgrade`，检查时的在册提交为 `439127b2`。用 `git diff --check e15a99b1 dd9896a2` 和 `git show --unified=0 dd9896a2` 核对 7 个源码文件和 34 条差异行，全部为注释增删，改动计数为 33 行新增、1 行删除。`dd9896a2` 是当前分支的祖先，生产入口中的七处注释均在。受理和 SSE 夹具修正另见 `592a3ecb`。本次仅增补本文件及本机隔离回执。[原质量复跑回执](quality-execution-20261215.md) · [A10 对照](m2-a10-local-regression-20261215.md)

## 32 运行时和 33 技能注释

| 入口 | 源码核对及对应行为断言 |
| --- | --- |
| `RunScheduleRepository.claim` | 行锁内递增 run 派发代次，后续以 owner、generation 组合续租或落账。node 执行租约与 attempt 由 `TraceStore` 管理。无 READY 节点且所有节点终止时，受保护运行或末审批拒绝、超时可再派发一次，聚合 run 终态。保留双抢占、旧代次拒绝和末审批聚合断言。 |
| `TraceStore.initialCommitFence` | 事务内检查已验证授权、run 派发、node 执行租约和 attempt 归属，`beforeCommit` 再检查一次。受理过期回滚、旧代次接管、遗失回执后只认原受理结果有各自用例。直接在初始模型提交栅栏的 `beforeCommit` 注入失效和换主，属于当前专项回执的未覆盖条件。 |
| `RunSnapshotService.prepareSnapshot` | App 守卫先运行。工具由已选发布或受控调试材料提供。能力包按精确版本、声明摘要和已登记版本校验，PLAN 专属引用不进入模型词表。工具角色/属性守卫先于启用状态和档案门槛。保留 Spring 装配、冻结内容、摘要不符拒绝、异源工具拒绝、按冻结快照回放和回放时角色检查。 |
| `AgentDriver.drive` | 只读刷新、历史复述或权威账号待办进入 `holdChunks`，缓冲条件下分片不发到客户端。原回应先入 attempt 检查点，终态采用核验结果、受控替代文本或错误。`RuntimeStreamTest` 覆盖普通转发的分片顺序，`PreviousQueryPostgresTest` 覆盖历史复述的受控答复、终态复用及零额外工具出站。现有测试没有独立订阅并逐条断言三条缓冲路径的 SSE 分片零出站。 |
| `AlgorithmAdapter.observe` | 按原调用关联查询 Job，404 且在发送栅栏以 CAS 取得发送权才创建。只读对账仅查询可核实的原 Job，`NOT_SENT` 或结果未知时原代禁止补发。可重试的只读调用要先证明原代未发送，由引擎授权创建新代。UID 和终态校验后留下观察证据，`SkillExecution.adoptAlgorithm` 按 `execution_fact`、`external_job_binding` 顺序锁定并采纳。保留超时后无额外创建、旧代证据拒绝和最终事实归并。 |
| `SkillAdapters.read` | 按阈值加一字节判定流式转存，原始 JSON 按原 Schema 验证。小响应通过原输出校验后才做投影；中途失败仅回收本次新建且绑定 run、call、attempt 的文件。保留已有引用、限额、Schema 不符、同批新产物补偿和清理恢复。 |
| `ArtifactStore.owned` | 查询先同时约束当前租户及主体、`READY` 和过期时间，传入 runId 时再查所属 run。管理端按 ID 下载的 `runId` 为空，真实 HTTP 双路径都保留。保留跨租户、跨主体、跨 run、已过期及真实字节校验断言。 |

## 34 保留用例矩阵

同一场景中的整类测试和参数均保留。以下方法标明用例进入复跑矩阵的依据。

| 应保留的场景 | 可核查的类及方法、参数 |
| --- | --- |
| 调度、接管和终态聚合 | `RunSchedulerPostgresTest` 全部 25 个方法，含 `twoRepositoriesCannotClaimSameGeneration`、`oldGenerationCannotRenewOrReleaseSuccessor`、`rejectedLastNodeStillDispatchesForTerminalAggregation`、`failedStartedEventRollsBackPendingTransitionAndDispatchGeneration`。保留 `RunSchedulerTimingTest` 的时钟用例和 `RunSchedulerReviewPostgresTest#renewalNeverRevivesExpiredOrForeignNodeAndCallLeases` 的 `expired-node`、`foreign-node`、`expired-call`、`foreign-call` 4 个参数。 |
| 受理、越权与实际成功出站 | 保留 `RunAdmissionBoundaryPostgresTest#controlledDraftCannotCreateRunOrCallWhenInteractivePoolIsFull`、`#reexecuteAndControlledReproduceUseTheSamePreWriteCapacityGate`。保留真实两个子进程的 `PublishedAdmissionHttpPostgresTest` 全部 20 项，含 `actualPublishedAdmissionAndOwnedWorkerReturnFullStatus`、`changedMainRootAndMissingScopesRejectBeforeEnginePayload`、`everyAdmissionWriteFailureRollsBackRunAuthorityNodesAndScopes`、`expiryDuringNodeMaterialsRollsBackButAfterActualCommitPreservesPendingAndSlot` 和 `ambientTransactionAndMissingFrameRejectBeforeAnyAuthorityOrAppIo`。保留独立进程、真实 PG 和出站计数。 |
| 冻结装配和回放 | `RunSnapshotAssemblyTest#containerInjectsTheSnapshotCollaboratorIntoTheFacade` 保留三个注入对象身份断言。`CapabilityRunSnapshotTest` 的三项为 `exactPackageEnvironmentRouteAndEveryLogicalToolOriginArePersisted`、`mismatchedSkillIdentityDigestRouteAndGraphVersionFailBeforeRunWrite`、`frozenReplayUsesOriginalSourcesRejectsCorruptionAndLeavesLegacyUntouched`，分别保留冻结对照、失败前零写入、回放零依赖重读。`ReplayRoleModeTest#replayChecksFrozenSkillAndAppModes` 保留 App、技能两方角色。 |
| SSE 顺序、冻结历史与受控输出 | `RuntimeStreamTest#deliversProviderChunksBeforeFinalResponse` 保留两段顺序及终帧。`PreviousQueryPostgresTest#restatementConstrainsModelAndIgnoresAnUnrequestedToolCall` 保留注入伪分片、终态复用、模型一次、工具与事件零记录。`#correctsHistoricalFixedAccountCountsOnlyForOwnedOrdinarySessions` 保留账号范围与历史文案。`FreshReadTest` 和 `FixedAccountCountsTest` 保留纯规则校验，`ChunkBusRedisTest` 保留真实缓存与断开恢复。`PortalRunEventsSseLifecycleTest` 的 `actualPendingFlushRequiresDrainAndFreshGenerationBeforeCursor` 保留 drain、generation、revoke 三个负例，`revokeAndPartialUnknownNeverAdvanceCursor` 保留两个负例，`originalRequestBootstrapAndContinuousCursorTerminal` 保留整条游标。 |
| 跨调用幂等及未知结果 | `BusinessIdempotencyAcrossCallsTest#expiredReprepareAcrossCallsKeepsOneBusinessEffectAndFrozenOldPlan`、`#sameIntentDifferentPayloadConflictsWhileExplicitOtherIntentsAndScopesStaySeparate`、`#concurrentCallsGrantOnceAndUnknownNeverReleasesWhileUndeclaredPlansKeepOldKey`。其余两项保留冻结意图、固定原参数与遮蔽副本。另保留 `AgentReceiptLostRecoveryGateTest#receiptLostAfterExternalAcceptRecoversWithSingleAcceptance`。 |
| 算法派发、代次和观察结果 | `AlgorithmExecutionPostgresTest` 全 29 项，包括 `ackLostThenNewAdapterQueryConvergesWithoutReplay`、`unsentReadonlyTransientFailureIsFencedBeforeRetryableFact`、`unknownFactNeverEntersReadonlyGenerationHandoff`、`oldExplicitAttemptCannotSendIntoPreparedNewReadonlyGeneration`、`staleObservationCannotAdoptReplacementBindingUid`、`sideEffectContractCannotEnterReadonlyGenerationHandoff`。保留既有测试签发模式及实际 PG。 |
| 原始输出校验、持久化和权限 | `ArtifactHandoverDeclarationTest` 全 10 项，含 `流式接收超64MB立即中止且继承外层deadline`、`真实存储路径绑定当前run归属且跨run拒绝与失败清理生效`、`多产物交接第二文件失败时第一文件整批补偿清理`。`ArtifactPersistenceTest` 全 22 项，含 `processInputRejectsOtherPrincipalAndTenantBeforeWorker`、`processInputRejectsExpiredUploadBeforeWorker`、`fiveMegabyteArtifactIsOpaquePersistentAndDownloadableOnlyByOwnerAndRun`、`schemaFailureDeletesExactObjectAndLeavesDurableCleanupRecord`、`processOutputStorageFailureCompensatesOnlyNewObjects`、`processOutputPersistsBinaryWithExecutionOwnership` 和 `httpDownloadRoutesReturnBytesAndRejectSpoofedIdentityAndWrongRun`。保留真实 PG、MinIO、失败注入和出站顺序。 |
| 对账及原调用所有权 | `ReconciliationProofTest` 全 34 项，含 `repeatedQueriesReturnSameProofWithoutReexecution`、`attemptChangesDuringQueryPreventPublishingProofForNewGeneration`、`queryTimeoutDoesNotCreateProofOrResend`、`proofHttpRequiresVerifiedInternalTicketAndExactOriginalOwner`，以及普通 HTTP、异步 HTTP 各自 404 和 5xx 的结果未知断言。 |
| 发布与门户辅助回归 | 保留 `PublishPinTest` 8、`PublishTransactionTest` 19、`EvaluationSemanticDigestTest` 7，及网关 `GatewayPublishedRunProxyTest` 33、`PortalRunEventsSseLifecycleTest` 38、独立 TLS 套件全部 40 条及各参数。原 A10 增量应用与运行用例各按自己回执追溯。 |

## 结果、原因及处置

| 场景 | 原记录及本机实际结果 | 处置 |
| --- | --- | --- |
| 发布受理 | `6f787bbc` 原始 XML 为 1 个失败、0 个异常、0 条跳过。失败发生在 App 子进程装配，20 个实际测试体未运行，父进程未得到 ready，并明确报告 `IntegrationConfigReleases` bean 缺失。`592a3ecb` 的纯夹具修复后同类 20 项全通过，`dd9896a2` 专项回执也为 20/20。普通受理两个历史环境跳过，在候选实际 PG 均已执行并通过。 | 保留原失败 XML 与修复后回执的映射。两组受理仍保留各自进程和权限断言。 |
| 产物和对账 | 历史未装配 MinIO 和 PG 条件时分别跳过 22、34 条。提交内历史另一环境实跑为 10/10 和 34/34，范围单独计。`6f787bbc` 和 `dd9896a2` 同配置均执行技能 101 条，98 通过、2 失败、1 异常、0 跳过。A10 两侧再次同结果。对账 1 个失败是 `ordinaryHttp404And5xxRemainUnknown` 预期 UNKNOWN、实际 null。产物 1 个失败是 `processOutputStorageFailureCompensatesOnlyNewObjects` 的补偿断言，1 个异常是 `processOutputPersistsBinaryWithExecutionOwnership` 的声明、归属或内容检查。算法 29、交接声明 10、票据 6 均通过。 | 三条问题保持开放。技能第一次漏装配签发时出现的票据错误属于前置装配失败，已用既有 `ServiceTicketsTest` 和同一运行顺序重新核验。35 中依赖失败或异常产物用例的夹具合并等待对应回执通过。 |
| Windows 网关及 TLS | 初次在 Linux 一并选中 Windows 子进程夹具时，网关装配组出现 38 失败、41 异常、0 跳过。Windows 按项目目录及本机 Java 装配后，发布代理与门户 SSE 的独立 71 项全过。混跑的 TLS 40 项中 39 通过、1 失败、0 异常、0 跳过，`plainObserverDetectsApplicationAndAdditionalConnectionNegativeControl` 未观察到应用标记。同一次 Maven 另有 330 秒 fork 超时。该方法在原基线和候选单跑各 1/1。 | 保留混跑失败、进程超时和单跑回执，TLS 整组原因待定位。A10 的正式 IAM/降级/本地认证各侧 42 项全绿，旧 `PortalSessionHttpTest` 另有相同的 1 失败、7 异常。 |
| 授权目录 | `AuthorityPolicyTest` 专项原基线 14 项为 12 通过、2 失败、0 异常、0 跳过。两条为 `catalogSeparatesActionsAndModesAndKeepsUnusedEntrypointsDisabled` 和 `catalogCoversEveryActualControllerTemplateWithoutGrantingGatewayWildcards`。 | 两条继续保留，分别跟踪目录能力集合和路由模板解析。 |
| 前端与走查 | `6f787bbc` 和 `dd9896a2` 同命令均为 811 项，808 通过、3 失败、0 跳过。会话恢复两条有断言失败，语义挂载一条缺相邻工程材料，仍按已执行失败登记。首次候选多一条源码扫描超时，统一并发及单例时限后通过。候选三端构建通过。历史 U 批的 749 通过及 1 环境豁免单列。 | 保留失败和原走查。管理端下载、使用端 `/v1`、`LAST_REAL` 零出站和 OpenAPI 上传、建草稿、换 YAML、错误分支继续依各自脚本。A10 的 mock 浏览器回执没有覆盖这两个归档候选的实链路。 |

本专项为定向复跑。全量 Maven、全量 API E2E、U01–U18 按卡验证、三条缓冲路径的独立 SSE 客户端及 TLS 整组稳定性均没有在本次建立签收回执。技能三条，授权目录两条及前端三条按上述处理继续留在矩阵。35 逐项比较用例 ID、四组参数及关键断言，36 用同一候选实测管理端下载和 OpenAPI 参数化浏览器替代覆盖。原报告链接中的历史浏览器结果只用于核对原脚本独有断言。[原复跑报告](quality-execution-20261215.md#34-实际回执) · [M1 夹具修复与原始回执](m1-preflight-20261215.md#平台发布与运行基线复跑) · [A10 逐项对照](m2-a10-local-regression-20261215.md#逐项登记的基线问题)

## 本次补跑

使用 Git 提取的固定提交、本机专用 WSL、`unshare --net`、缓存 Maven 依赖、独立 PostgreSQL 16.16、Redis 8.8.0 和 MinIO，每次重新初始化。原始命令、进程状态及 XML 收集到本工作树 `.local/m2/quality-peer/`。两侧共同补跑 `RunSnapshotAssemblyTest`、`ReplayRoleModeTest`、`PreviousQueryPostgresTest`，分别对应快照依赖装配、回放角色及历史复述的终态保护。

```sh
cases=RunSchedulerTimingTest,RunSchedulerPostgresTest,RunSchedulerReviewPostgresTest,BusinessIdempotencyAcrossCallsTest,RunAdmissionBoundaryPostgresTest,CapabilityRunSnapshotTest,FreshReadTest,FixedAccountCountsTest,ChunkBusRedisTest,AgentReceiptLostRecoveryGateTest,RunSnapshotAssemblyTest,ReplayRoleModeTest,PreviousQueryPostgresTest
# 候选额外设置 cases="$cases,RuntimeStreamTest"
unshare --net sh .local/m2/isolated-runtime-tests.sh "$source" "$maven_cache" engine-runtime "$cases"
```

| 固定提交 | 通过 | 失败 | 异常 | 跳过 | 进程退出 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `6f787bbc9d4a95e411c98770ea5515c0e7067fce` | 69 | 0 | 0 | 0 | 0 |
| `dd9896a2ccc6e78a9263f1e818eeed39d5fa2e85` | 70 | 0 | 0 | 0 | 0 |

逐份比对 Surefire XML 的类名、方法名、参数索引及状态。两侧共有的 69 个测试标识和结果一致，新增的一项是候选的 `RuntimeStreamTest#deliversProviderChunksBeforeFinalResponse`。新补的快照装配 1 项、回放角色 1 项、历史查询 4 项在两侧均通过。第一次把原始 `6f787bbc` 流式夹具纳入整组时停在首个 `RuntimeStreamTest`，在没有生成用例结果前终止本机执行。其余 69 项另起同条件进程完成。流式用例采用 `592a3ecb` 修复回执和 A10 两侧结果证明行为。原始终止日志为 `base-6f787bbc.log`，有效两侧回执为 `focused-{6f787bbc,dd9896a2}.log`、`focused-exit.tsv` 和同名 `-surefire/` 目录。[流式夹具修复](m1-preflight-20261215.md#平台发布与运行基线复跑) · [A10 同条件对照](m2-a10-local-regression-20261215.md#复验结果)

## 技术核验意见

- 32 本机技术核验通过。四处注释与平台源码一致，补齐 Spring 装配和回放回执，受影响回归在同范围两侧无新增失败、异常或跳过。逐分片缓冲和初始模型提交栅栏的沙箱注入缺口已单列。
- 33 本机技术核验通过。三个方法的授权、恢复及补偿边界在源码逐项核对。两侧同批技能回归通过项目一致，保留现有两条失败和一条异常。
- 34 本机技术核验通过。完成定向复跑、按方法或参数保留、历史记录和未运行范围登记。35 的夹具等价和 36 的真实浏览器替代覆盖分别按原门槛继续，既有失败及 TLS 稳定性跟踪继续开放。A10 按卡签收依 M5 证据。
