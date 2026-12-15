# 台账 35 运行时测试夹具合并回执

2026-12-15，在 `feature/offline-agent-release-upgrade` 合并五类平台运行时测试的重复初始化和测试身份。合并前后均执行 14 项，全部通过，失败、异常和跳过各为 0。用例 ID、参数化集合、断言、故障注入顺序及各类清理逻辑逐项核对。基线入口见 [质量专项同行复核](m2-quality-peer-review-20261215.md)。

## 本次合并

- 五类测试每次 `@BeforeAll` 分别调用 `EngineTraceTestFixture.migrated()`。每类仍独立创建 `DriverManagerDataSource`、`JdbcTemplate`、`DataSourceTransactionManager` 与 `TraceStore`，按原数据库坐标和 `engine` schema 执行同一 Flyway 迁移。两侧日志各有五次 Flyway 启动。各类自己的事务和生命周期保持原顺序。
- 测试身份统一由工厂创建。五类仍分别获得 `engine-test` 租户下的 `alice`，角色 `EDITOR`，属性为空。三类空会话使用同一个参数化插入，原 `h4_`、`h5_`、`h6_` 前缀和各自 App 代码原样传入，UUID 仍在创建会话时独立生成。
- 发布受理的 Engine HTTP、App 子进程及观察数据源继续各用其专属初始化，普通受理仍用单独的限额库。带发布快照的会话、审批结果、回执丢失的模型与工具出站、重放输入和租约由原测试持有。技能产物和对账组的既有红项按 [质量专项同行复核](m2-quality-peer-review-20261215.md) 继续跟踪。

## 现场对照

基线取 `2da50f4a6d271d425fb21d207cda2188fc148eae`。候选从同一提交归档，仅叠加下列六个测试源文件。两份快照在不同的 WSL 回环网络命名空间中各自初始化真实 PostgreSQL 16.16，使用相同 JDK 21、数据库迁移、固定桩、测试类顺序和 Maven 参数。两侧的 PostgreSQL、Redis 与 MinIO 均为独立本机进程，访问平台数据库、业务端点和 E2 的次数为 0。

| Surefire 用例 ID | 合并前 | 合并后 |
| --- | --- | --- |
| `AgentD2RequestPersistTest#requestMaterialPersistsBeforeModelDispatchAndCarriesAdoptedTools` | 通过 | 通过 |
| `AgentD2RequestPersistTest#unlinkedRunWritesNoSessionEvents` | 通过 | 通过 |
| `AgentEngineShadowTest#cancelledTurnAbortsWithoutDispatch` | 通过 | 通过 |
| `AgentEngineShadowTest#interruptedTurnClosesWithInterruptedAndLeavesInputForRedelivery` | 通过 | 通过 |
| `AgentEngineShadowTest#shadowTurnProducesCompleteEnvelopeWithPairedToolCalls(Boolean)[1]`，参数 `null` | 通过 | 通过 |
| `AgentEngineShadowTest#shadowTurnProducesCompleteEnvelopeWithPairedToolCalls(Boolean)[2]`，参数 `true` | 通过 | 通过 |
| `AgentEngineShadowTest#shadowTurnProducesCompleteEnvelopeWithPairedToolCalls(Boolean)[3]`，参数 `false` | 通过 | 通过 |
| `AgentReceiptLostRecoveryGateTest#receiptLostAfterExternalAcceptRecoversWithSingleAcceptance` | 通过 | 通过 |
| `ApprovalPolicyEnforcementTest#askPolicyRecordsAskedEventWithConfirmationContext` | 通过 | 通过 |
| `ApprovalPolicyEnforcementTest#laterNeverPolicyOverridesEarlierAskOnReplay` | 通过 | 通过 |
| `ApprovalPolicyEnforcementTest#neverPolicyBlocksBeforeRegistrationAndReplays` | 通过 | 通过 |
| `ChatTurnEventLinkageTest#failedRunReplayReturnsSameRunWithoutDuplicateTurn` | 通过 | 通过 |
| `ChatTurnEventLinkageTest#secondTurnAppendsDistinctEventsAndReplaysLandOnOwnRuns` | 通过 | 通过 |
| `ChatTurnEventLinkageTest#turnLifecycleBindsRunEarlyAndReplaysToSameTurn` | 通过 | 通过 |

逐项比对两次 Surefire XML 的类名、用例名和结果。对源文件仅屏蔽迁移的 JDBC 初始化、测试身份、三处空会话插入及相应 import，余下源码逐字一致。审批前拒绝、派发前持久化、同次工具配对、不重发副作用及终态重放的原有断言均实际执行。

~~~text
mvn -o -B -ntp -fae -pl engine-runtime -am -Dtest=AgentD2RequestPersistTest,AgentEngineShadowTest,AgentReceiptLostRecoveryGateTest,ApprovalPolicyEnforcementTest,ChatTurnEventLinkageTest -Dsurefire.runOrder=reversealphabetical -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-Xmx1024m -Dsurefire.timeout=180 test
~~~

原始回执保存在工作树 `.local/m3/q35-runtime-base.log`、`q35-runtime-candidate.log` 和 `q35-runtime-parity.log`。候选快照下列文件的 SHA-256 用于绑定本次回执。

~~~text
0e01122806720194067ee5637d3d3f82549944078bd608dc0fd8ad0638d62336 AgentD2RequestPersistTest.java
d5bc59829eb9a504df7b80576aef56264255251cc128a5ff270015a4a1464b40 AgentEngineShadowTest.java
0b3f592b4cdb7eeb99c9d0a60327e42df61601b96d517071bc866d4a1ae10972 AgentReceiptLostRecoveryGateTest.java
94dcd50435588983a3f946762b01dbaaf6a3d40b55af1a7bc40d6c9ec3250c72 ApprovalPolicyEnforcementTest.java
382ccba58590706e082c9d20837c6525b36568b62e126d52fea136496a01da1f ChatTurnEventLinkageTest.java
3c842b9c2969b4b8d03fa33ef4c6acfe99726ef086188ffdc81cc1e5c784854c EngineTraceTestFixture.java
~~~
