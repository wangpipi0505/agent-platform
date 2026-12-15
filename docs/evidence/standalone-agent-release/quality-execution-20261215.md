# 32–34 核心注释与测试复跑

日期 2026-12-15。唯一实施分支 `feature/offline-agent-release-upgrade`。质量对照基线 `6f787bbc`，候选 `dd9896a2`。此前的定向回执 `592a3ecb` 附 [M1 开工记录](m1-preflight-20261215.md#平台发布与运行基线复跑)。

## 32、33 注释核对

| 事项 | 方法及本次说明 | 对照行为 |
| --- | --- | --- |
| 32 | `RunScheduleRepository.claim` / `TraceStore.initialCommitFence` 解释 run 与 node 双层租约、派发代次、授权与提交前复查。 | 保留节点接管、审批终态聚合、旧代次失效及回执丢失恢复。 |
| 32 | `RunSnapshotService.prepareSnapshot` 解释发布引用、注册版本与摘要、PLAN 工具、App 守卫、主体守卫和工具档案。 | `CapabilityRunSnapshotTest` 比对工具词表及冻结来源。 |
| 32 | `AgentDriver.drive` 解释提供商分片暂缓向客户端输出，以及原答复检查点和终态接手。 | 保留 SSE 事件顺序、只读刷新、权威待办答复与回执持久化。 |
| 33 | `AlgorithmAdapter.observe` 解释首次派发、原调用 UID、未发送栅栏、只读对账及完成锁顺序。 | 保留空外部发送、原 Job 识别、过期回执拒绝及单次副作用。 |
| 33 | `SkillAdapters.read` / `ArtifactStore.owned` 解释超限流式转存、原始 Schema、部分失败清理及租户、主体与 run 范围。 | 保留真实存储、产物越权和部分失败补偿。 |

`git diff --unified=0 e15a99b1 dd9896a2` 的七个文件变更行逐项比对全部属于注释。同行、运行时及技能安全核验仍按台账。

## 34 实际回执

使用专用 WSL 发行版的独立 Linux 网络命名空间。真实 PostgreSQL 16、Redis 8.8、MinIO RELEASE.2025-10-15T17-29-55Z 均监听测试回环口，使用全新的专有数据库与存储目录。Redis `PING`、PG 查询及 MinIO 就绪探针均通过。Windows 网关测试使用 Temurin 21，保留项目要求的 `agent-platform` 根目录和 `java.exe` 子进程入口。

| 范围 | 候选实际结果 | 处理依据 |
| --- | --- | --- |
| 运行时 `RunSchedulerPostgresTest`、`RunSchedulerReviewPostgresTest`、`RunSchedulerTimingTest` | 25、13、3 项全通过 | 全部保留。其中 25 项补齐先前只跑最后审批的记录。 |
| 运行时受理、SSE 与行为 | `RunAdmissionBoundaryPostgresTest` 2、`RuntimeStreamTest` 1、`CapabilityRunSnapshotTest` 3、`AgentReceiptLostRecoveryGateTest` 1、`BusinessIdempotencyAcrossCallsTest` 5、`FreshReadTest` 2、`FixedAccountCountsTest` 3、`ChunkBusRedisTest` 6 项全通过 | 保留真实授权受理、流式顺序、业务副作用一次性及断线。运行时这一轮共 64 项，无失败、异常或跳过。 |
| 真实已发布版本受理 | `PublishedAdmissionHttpPostgresTest` 20 项全通过 | 在同候选的独立 PG 环境运行 App/Engine HTTP 子进程，保留原夹具、鉴权与出站断言。Linux 启动转换只处理 JDK 文件名和类路径分隔符。 |
| 发布和评测 | `PublishPinTest` 8、`PublishTransactionTest` 19、`EvaluationSemanticDigestTest` 7 项全通过 | 保留精确发布、事务边界及评测绑定。V132 在本轮专用库实际迁移成功。 |
| 技能目录和执行 | `ServiceTicketsTest` 6、`ArtifactHandoverDeclarationTest` 10、`AlgorithmExecutionPostgresTest` 29 项全通过 | 保留授权票据边界、输出声明、首次派发、UID 绑定、终态采纳和不重发的断言。 |
| 技能对账 | `ReconciliationProofTest` 34 项，33 通过、1 失败、零异常和跳过 | `ordinaryHttp404And5xxRemainUnknown` 预期 UNKNOWN，实测为 null。相同装配在 `6f787bbc` 复现。保留该用例及所有反例。 |
| 产物持久化 | `ArtifactPersistenceTest` 22 项，20 通过、1 失败、1 异常、零跳过 | `processOutputStorageFailureCompensatesOnlyNewObjects` 补偿断言失败，`processOutputPersistsBinaryWithExecutionOwnership` 报输出文件声明、归属或内容检查异常。相同装配在 `6f787bbc` 复现，保留原夹具与断言。 |
| 授权目录 | `AuthorityPolicyTest` 14 项，12 通过、2 失败、零异常和跳过 | 工作负载能力集合断言与 Spring 路由文本解析在 `6f787bbc` 复现。保留目录专项及新 Bundle 授权绑定检查。 |
| Windows 网关 | `GatewayPublishedRunProxyTest` 33、`PortalRunEventsSseLifecycleTest` 38 项于独立复跑全通过。 `PortalEventsTlsTest` 40 项，39 通过、1 失败、零异常和跳过 | 整组中的 `plainObserverDetectsApplicationAndAdditionalConnectionNegativeControl` 未观察到预期应用标记。原基线和候选同一方法单独复跑均通过，保留原整组失败与 330 秒进程预算超时记录。 |
| 前端 | `6f787bbc` 和 `dd9896a2` 同一对照入口均为 811 项，808 通过、3 失败。候选 TypeScript 和三端生产构建成功 | 失败为会话恢复两条及语义挂载一条。语义挂载测试缺少相邻工程材料，作为装配缺口记录。首次候选全量另外出现响应式源码扫描超时；统一并发和单例时限后该用例通过。 |

技能对照两轮分别执行 101 项，均为 98 通过、2 失败、1 异常、零跳过。首次单独运行技能测试未显式装配测试签发模式，造成旧测试的服务票据错误。复跑用既有 `ServiceTicketsTest` 显式装配，其他测试保持原有方法、参数和断言。该用例顺序依赖纳入夹具评估。

执行入口按模块和环境记录。每轮使用 Java 21，并按上表列出的现有测试筛选。Linux 分别在新的私有网络命名空间初始化 PG、Redis 和 MinIO，复用同一组版本和配置。Windows 网关纯 HTTP 夹具使用相同的 PowerShell 环境，设置 `SPRING_AUTOCONFIGURE_EXCLUDE` 排除 `DataSourceAutoConfiguration`、`FlywayAutoConfiguration`。

```text
mvn -o -B -ntp -fae -pl app-management,engine-runtime,monitor,skill-registry,platform-gateway -am -Dtest=<本节各模块用例清单，真实发布HTTP和ServiceTicketsTest单列> -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
mvn -o -B -ntp -pl engine-runtime -am -Dtest=PublishedAdmissionHttpPostgresTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
mvn -o -B -ntp -pl skill-registry -am -Dtest=ServiceTicketsTest,ArtifactHandoverDeclarationTest,ArtifactPersistenceTest,ReconciliationProofTest,AlgorithmExecutionPostgresTest -Dsurefire.runOrder=reversealphabetical -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
mvn -o -B -ntp -pl platform-gateway -am -Dtest=GatewayPublishedRunProxyTest,PortalRunEventsSseLifecycleTest,PortalEventsTlsTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.timeout=330 test
mvn -o -B -ntp -pl platform-gateway -am -Dtest=PortalRunEventsSseLifecycleTest,GatewayPublishedRunProxyTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.timeout=600 test
npm --prefix web run test -- --maxWorkers=4 --testTimeout=15000
npm --prefix web run build
```

## 35、36 的处理证据

- 共享夹具候选仍为 PG 初始化、测试身份和最小请求。运行时普通受理与独立 App HTTP 进程具有不同的授权与事务边界。技能产物的 MinIO 写入和补偿依赖实际存储与现有故障顺序。以本次逐项结果为对照，保留失败及异常场景。
- `live-artifact-download-check.js` 通过固定 run/产物 ID 打开管理台并点击下载，目前的 `artifact.test.ts` 对照范围不足以替代页面请求与真实下载。保留脚本，替代测试需要动态造数并核对响应大小和摘要。
- `openapi-import-start.js` 通过管理台完成空文档拦截、文件上传、预览、支持项选择和补充导入。静态 `openapi-import.test.ts` 可以复用请求和解析断言，真实页面替代仍需覆盖这些步骤及 YAML 换文档。保留建草稿、换文档、网络和错误脚本。

实际原始回执保存在工作树 `.local/m1-baseline/`。34 的保留清单、对照输入、通过/失败/异常/跳过和夹具范围均有回执，提交待对应角色核验。35 仍须对照合并前后的原用例及断言，36 仍须有实际浏览器替代证据。
