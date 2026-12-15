# M1 开工核对和来源回读

日期 2026-12-15。分支 `feature/offline-agent-release-upgrade`。核对源码 `6f787bbc9d4a95e411c98770ea5515c0e7067fce`。

## 01 集成基线

- 专用工作树已检出优化分支。开工时工作区干净，`git ls-remote` 回读优化分支与本地一致。
- `main`、`platform-e2-20261214-r3` 与优化分支起点均为 `6f787bbc`。U 批签认标签 `acceptance/u-stage4-20261210` 指向 `83e58fef`，祖先检查通过。U11、U12、U17、U06 补验目录及 QuickBuildWizard、ErrorBanner、DataPage、TaskCard 在专用工作树可查。
- `node scripts/verify-contracts.mjs` 退出 0。冻结契约、跨模块依赖、能力包声明通过。路由目录有 17 条既有 `STALE` 提示。

## 02 已发布候选与冻结来源

用 local-v12 网关的现有开发登录取得临时会话，通过管理 GET 回读应用、版本、冻结快照与评测。另在本机 `agent_platform_u01_e2e` 以 `BEGIN READ ONLY` 查询 `app.publish_commit` 和 `app.publish_pin`，事务读只读标志为 `on`，结束回滚。保留公开给维护者的元数据。读取过程没有发起评测、改发布指针或调用候选应用的工具。

| 发布版本 | 平台版本行 / 当前指针 | 发布收据号 | 评测报告 | candidateSha256 | 评测 semanticDigest |
| --- | --- | --- | --- | --- | --- |
| `um-assistant@3` | 13 / v3 | `v07-um-5` | `er_4d172493-faf0-453f-9409-c485b7cb3cbe` | `d6c5a16599a6fbf09d6b75619974b752f926ae8f1c27710bd38873e422b6e3b6` | `8683cde248489e6f0e9ee97019dcc0612b8bfb76374456ab3dc0618227d00b54` |
| `ap-build-assistant@4` | 7 / v6 | `u12-publish-v2-12` | `er_fb6719b9-aa98-4dcd-a6fa-63a0a7207d78` | `6482bb731265689bb094fe8e45b1edd377cfaac5ef4f7be4c8c199005852d3af` | `ed906fffa7a723f85e67651e3ef3e69637d62d351e65d8bea057cd23310b1e87` |
| `status_desk_1211@1` | 22 / v1 | `closure-health-v1` | `er_1f9fa6e1-28cf-411b-8324-6857047bb584` | `3b48b2d0a4e4d6d2cffef998388d4843df2be7660500fdb7bb8dd01c6121c51a` | `8587f3433a4e4a640371f300321e5f920a6b36eb493aea83348cd3295193272f` |

三条发布收据与版本候选摘要一致，发布绑定的评测均回读为 `ACCEPTED` 且候选摘要、语义摘要一致。三个应用当前的本体集成 pin 状态为 `DISABLED`，其中构建助手的 pin 行指向 v6。此表用各历史版本的 `publish_commit` 绑定来源。`u01-stage1-v2` 当前为草稿，无发布版本及提交收据，作为来源拒绝例。

- `um-assistant@3` 作为首个送核验的 lite 样本。CHAT 定义含内嵌提示词和一个冻结模型，方案预检需要 `chat`、`tool.http`、`model.byo`、`confirm.local`。五项 HTTP 技能同步执行，查询和写入的技能语义均随包保留。冻结模型声明 `chat`、`tools`，上下文 32,000 是平台端点能力上限，样例未声明等值的最小要求。部署侧提供实际连接和凭据。宿主按 11 §7.8 承担原有 `UM_ADMIN` 及数据范围授权，运行时按 `userKey` 隔离。M1 写入 smoke 使用桩，M2 另验相同守卫、确认及结果未知场景。
- `ap-build-assistant@4` 含平台管理读取与构建写入口，四项构建动作的冻结技能现处于归档状态。列为平台依赖拒绝场景。
- `status_desk_1211@1` 的只读技能依赖平台网关自身的健康端点，列为平台依赖拒绝场景。

在版本快照直接读取 `dependencyVersions.skillRefs`，逐项和技能中心同版本的标识、摘要比对均一致。

| 技能 | 冻结版本 / 记录 ID | 冻结 SHA-256 | 独立装配要求 |
| --- | --- | --- | --- |
| `um-list-approvals` | v2 / 62 | `fd5f3d53cc686d3277f15747d65c1f623c615a7625444ee5571f95d86d736df0` | 只读 HTTP |
| `um-list-users` | v2 / 63 | `85f40b0dc667ed85743173788ab3967564bd05232730ed06fb4ec15e66fa4be4` | 只读 HTTP |
| `um-list-keys` | v2 / 64 | `0fa4c8d949dc36f2be86afaced54f40ba3fef2d393fb2e50024adbcb3a0798a8` | 只读 HTTP |
| `um-approve` | v1 / 59 | `e67d8101bfaa53f65c4b4873ff5b248657065b3e08c513d0f3c485dd354b7960` | 非幂等写，保留业务意图与单步确认，未知结果人工核对 |
| `um-reject` | v1 / 60 | `b083cc23366b71dbec035dc85e7b24b610a7b833b18035b353cf81f04f398fb2` | 非幂等写，保留业务意图与单步确认，未知结果人工核对 |

`v07-um-directory` 共 2 条数据集用例，评测结果条数相同，断言快照存在，数据集存档 SHA-256 `7a5f93ed3691386c70b7d50b1257f5539336e47695c39f850d82332a2ecf701b` 与发布快照所载一致。管理端数据集 GET 针对原提升者过滤，该直送评测的数据集通过测试库的只读核对确认。04 应使用 monitor 的内部授权读路径。历史评测在写库前按 `Json.write(frozenCases)` 哈希，`jsonb` 回读改变对象属性顺序。既有摘要作为来源证据留存，Bundled 文件另签实际字节的摘要。对照 [EvaluationService](../../../monitor/src/main/java/cn/agentplatform/monitor/application/EvaluationService.java) 与 [DatasetService](../../../monitor/src/main/java/cn/agentplatform/monitor/application/DatasetService.java)。

02 提交核验的范围是平台来源、冻结依赖和 lite 能力预检。离线依赖装配、包 smoke 及无平台验包在 04/05 实测。

## 03 Bundle 标识的首批验证

| 验证 | 结果 |
| --- | --- |
| `mvn -B -ntp -pl agent-bundle -am -Dtest=BundleReleaseIdTest -Dsurefire.failIfNoSpecifiedTests=false test`，Windows / JDK 21.0.12 | 功能实现前 11 项如预期未通过，均命中标识及规范化的待实现路径。 |
| `mvn -B -ntp -pl agent-bundle -am test`，Windows / JDK 21.0.12 | Reactor 实际执行 `agent-bundle` 的 11 项，全部通过。含附录 D 规范化、原始字节校验、内容和标识篡改、重复键、非 UTF-8 与非法 Unicode。传递依赖禁用平台模块规则通过。 |
| `node scripts/verify-contracts.mjs`，Node v24.16.0 | 两份附录 D 的输入在 Java 和 Node 复算得出相同的 `releaseId`、签名输入字节与 SHA-256。签名输入哈希是 `1fa758132518d962152d0c663ff976f070054d746e6355c7471f4ceeea1b0b2c`。既有契约保留 17 条路由 `STALE` 提示。 |
| Python Draft 2020-12 Schema 校验 | Bundle、信任清单及模型要求的 3 份元 Schema 检查通过。3 个正例通过，21 个反例均拒绝，覆盖路径、来源、档位、私钥字段和模型端点或凭据混入。 |

`agent-bundle` 接入现有 Maven 入口。标识实现使用 JCS Java 库，限定 JSON 整数在 JavaScript 安全整数范围内，并检查重复键、字符串与 UTF-8。Node 使用独立的向量复算实现。[RFC 8785](https://www.rfc-editor.org/rfc/rfc8785.html)

首批代码提交 `1f5e149f`。三个 Schema 为评审稿，暂选 Ed25519。后续仍需实现 `contentDigest`、信任验证及轮换/吊销反例、能力跨字段匹配及验包入口。[Bundle v1 评审稿](../../../contracts/agent-bundle/README.md)

## 平台发布与运行基线复跑

从 `6f787bbc` 提取基线源码和契约，在专用 WSL 发行版 `AgentPlatformOfflineReleaseTest` 里以 JDK 21.0.13.1 和 PostgreSQL 16.16 运行。原基线和夹具修复候选使用本发行版内独立的测试库集群。测试的 App 子进程原按 Windows 的 Java 路径和分号类路径启动，隔离环境用本机 JDK 启动适配脚本完成同样的 App 子进程调用。E2 在 Windows 主机的运行环境和业务库用于前述只读回读。

首次实际执行时 `PublishPinTest`（8 条）、`PublishTransactionTest`（19 条）通过。`PublishedAdmissionHttpPostgresTest` 的 App 子进程缺少实际业务组件，启动失败，测试体未执行。`RuntimeStreamTest` 进入执行器关闭等待，排查发现测试依赖其他套件预先注册的签发模式，且服务端监听 socket 在执行器之后关闭。终止该隔离测试进程，重跑另两套相关用例。

候选 `592a3ecb` 补齐 App 子进程实际配置发布、发布门禁和宿主回报组件。在流式测试中显式装配测试签发模式、为监听与连接读取加超时、按资源依赖收尾。用例和断言全部保留。以下是 6 类定向复跑结果。

```powershell
mvn -B -ntp -fae -pl app-management,engine-runtime,monitor -am "-Dtest=PublishTransactionTest,PublishPinTest,EvaluationSemanticDigestTest,PublishedAdmissionHttpPostgresTest,BusinessIdempotencyAcrossCallsTest,RuntimeStreamTest" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=-Xmx1024m" "-Dsurefire.timeout=180" test
```

| 测试类 | 执行 / 通过 | 失败 / 异常 / 跳过 |
| --- | ---: | ---: |
| `PublishTransactionTest` | 19 / 19 | 0 / 0 / 0 |
| `PublishPinTest` | 8 / 8 | 0 / 0 / 0 |
| `PublishedAdmissionHttpPostgresTest` | 20 / 20 | 0 / 0 / 0 |
| `RuntimeStreamTest` | 1 / 1 | 0 / 0 / 0 |
| `BusinessIdempotencyAcrossCallsTest` | 5 / 5 | 0 / 0 / 0 |
| `EvaluationSemanticDigestTest` | 7 / 7 | 0 / 0 / 0 |
| 合计 | **60 / 60** | **0 / 0 / 0** |

Reactor 退出 0。原始日志保存在优化工作树的 `.local/m1-baseline`，对应 `platform-baseline-retry.log`、`platform-fixture-repair.log`、`platform-fixture-rerun.log` 和 `platform-fixture-final.log`。本次范围为 12 号要求的 6 类平台发布与运行基线定向用例，平台全量非回归和质量专项 34 的环境覆盖仍按各自验收口径执行。
