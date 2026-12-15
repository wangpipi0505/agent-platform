# M1 Bundle 实施与验收

实施分支 `feature/offline-agent-release-upgrade`，本轮接续 `d05c1490`，集成基线 `6f787bbc`。原始发布收据及版本摘要见 [M1 开工回执](m1-preflight-20261215.md)。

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
