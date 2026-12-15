# M1 Bundle 实施与验收

实施分支 `feature/offline-agent-release-upgrade`，本轮接续 `d05c1490`，集成基线 `6f787bbc`。原始发布收据及版本摘要见 [M1 开工回执](m1-preflight-20261215.md)。

本机正式 IAM 导出、下载、拒绝和交接包的后续签收见 [M1 本机 IAM 技术签收](m1-local-iam-20261215.md)。

## 02 冻结来源技术核验

2026-12-15，由 Codex 在同项目的 `local-v12` 测试环境使用网关管理 GET 重查 `um-assistant@3` 及发布操作 `v07-um-5`。收据为 `COMMITTED`，候选摘要、草稿修订号及源语义摘要与 `er_4d172493-faf0-453f-9409-c485b7cb3cbe` 的 `ACCEPTED` 结果相符。快照含内嵌提示词和一项冻结模型。模型同时满足 `chat`、`tools`，能力报告中的上下文容量属于源模型能力。

逐项请求技能中心的发布版本清单，比对五项 HTTP 技能的状态、版本记录标识和 SHA-256，全部一致。`agent_platform_u01_e2e` 测试库用只读事务检查数据集 `v07-um-directory`，检出一条与发布证据、评测候选均一致的冻结数据集，共 2 条用例，断言快照存在，回读后回滚事务。此项核验签收发布来源、冻结依赖及样例选型。离线签发、独立部署、权限和写入演练分别由 04、05 及 M2 验收。

## 03 技术验收记录

先添加内容摘要和信任轮换测试。在相关 API 实现前运行定向测试，编译报预期缺符号。补齐代码后，Maven Reactor 通过 17 项测试，零失败、异常及跳过。基线的 11 项 `releaseId` 测试全部保留。

| 核验入口 | 实际结果 |
| --- | --- |
| `mvn -o -B -ntp -pl agent-bundle -am package`（Windows / Temurin 21） | 25 项测试，零失败、异常及跳过。构建独立 `-cli.jar`，覆盖 canonical JSON、摘要、信任重启、轮换、吊销、回退、归档、随附文件和拒绝路径。 |
| `node scripts/verify-contracts.mjs` | Java/Node 共用标识向量及内容摘要向量，检查 Bundle 模块依赖边界。原有 17 条无阻断的门户目录/过期项告警保留。 |
| WSL `AgentPlatformOfflineReleaseTest`，`unshare -n`，`java -jar … bundle verify` | `/proc/net/dev` 只有 `lo`。首次导入测试信任版本 6 并验 lite，第二次独立进程从磁盘读信任并验 full。两次均退出 0，标识、归档 SHA-256 相同。 |

独立验包样本 `proof-app@3` 使用临时测试根和发布密钥，`releaseId` 为 `sha256:2141d59387339cc318b4ab1216220e2a734d56c62cfc42bc22e4cbe2667d72fd`，归档 SHA-256 为 `sha256:63be76d3cca0c12f623d0826631154ab4294b65aeb7d7ed83b326df4e63177f9`。此回执用于核验 03 的契约、签名和独立构建；M1 的真实应用交接以 04/05 的受权导出及复验记录为准。

## 04 冻结来源导出候选

已接入正式 IAM 下的版本导出和文件下载。应用服务按已验身份读取当前发布能力、版本和提交收据。评测与技能服务只接收按同一版本委托的精确读取。应用守卫、技能守卫、提示词、历史评测与模型用途进入交付。签名包回验后才提交下载回执，下载重新检查当前签名信任和归档摘要。

```powershell
node scripts/verify-contracts.mjs
mvn -o -B -ntp -pl app-management,monitor,platform-gateway,authority-service,skill-registry -am "-Dtest=FrozenBundleSourceTest,BundleExportBindingTest,BundleExportControllerTest,BundleVerificationTest,ReleaseTrustTest,BundleContentDigestTest,BundleRuntimeTest,BundleReleaseIdTest,OfflineTrustStoreTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

Windows / Temurin 21 项目范围定向验证 34 项全通过，零失败、异常及跳过，含 25 项 Bundle 测试、2 项授权资源绑定、7 项来源投影、签发和权限。相关服务 reactor 构建通过。另跑目录专项 `AuthorityPolicyTest`，候选及 `6f787bbc` 分别同为 14 项执行、2 项失败、零异常及跳过。失败涉及既有工作负载能力清单的断言和目录测试对 Spring 路由标签的解析，登记到 34 保留复核。

用已冻结的 `um-assistant@3` 对照原版本管理 GET、已提交发布收据和 ACCEPTED 评测，在测试库以只读事务取得两条数据集用例及五个精确技能契约。以候选导出闭包和签发组件生成实际归档。签发使用临时根及测试发布密钥。评测来源为已确认的 `DEMO`，保留原标记。实际数据源证明覆盖五条技能、内嵌正文、模型能力及两个评测用例；独立适配替换 HTTP 和模型的连接值，保留 HTTP 路由及写入确认语义。管理门户经正式 IAM 的在线签发和下载仍需在隔离候选复跑。本地包证明使用只读回读与同一签发组件，披露该入口差异以便核验。

## 05 真实冻结版本离线复验

`AgentPlatformOfflineReleaseTest` 在仅有 `lo` 的 Linux 网络命名空间中执行同一个样包。用 `java -jar … bundle verify` 读取归档、独立预置根和持久信任，对首次导入、下一次进程及目标档分别核验。

| 字段 | 值 |
| --- | --- |
| 来源和样包 | `um-assistant@3`，`v07-um-5`，原评测 `er_4d172493-faf0-453f-9409-c485b7cb3cbe` |
| `contentDigest` | `sha256:88aa6fbc38806ffda674c174c2c3664c2714a67d2dff68a75d4ededf4328f2f9` |
| `releaseId` | `sha256:a7c5a3234ccb918eb994d44a657c1e5c1b239c6534c0709134ad77df3596225e` |
| 归档 SHA-256 | `sha256:aa5c27b1b56f729d78fea9c2b22fe4dea8d31ed94f4fb9109e1abb77283117ec` |
| 独立测试根指纹 | `sha256:6bcb8c321eedc191d5e0d0a3524038d96c27079c33f47fe3fbdd1048969872dd` |
| 信任版本 1 | 旧钥 ACTIVE，lite 通过，进程退出 0 |
| 信任版本 2 | 新钥 ACTIVE、旧钥 VERIFY_ONLY，保留同一标识，full 通过，进程退出 0 |
| 信任版本 3 | 旧钥 REVOKED，同一归档以 `RELEASE_KEY_REVOKED` 拒绝，进程退出 1 |
| 回放信任版本 1 | 以 `TRUST_ROLLBACK` 拒绝，进程退出 1 |

安装交接状态与失败回收口径已写入 [Bundle v1 契约](../../../contracts/agent-bundle/README.md#M1-至-M2-安装交接)。以上归档完成了本地正反演练，因演练包含吊销而仅作为验包回执。M2 正常安装使用正式授权签发且现行信任仍接受的同一交接包。候选代码提交、归档标识及签收角色由 12 号台账记录。
