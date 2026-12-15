# M2 冻结流程导出

2026-12-15 在本机 Java 21 环境验证台账 10 的 FLOW 交付。以 `439127b2` 的优化分支工作区加本次改动复测。平台应用版本及发布收据仍是导出入口的权威来源。新入口复用共用执行内核校验冻结的 [Graph v1.0](../../../contracts/graph-definition.schema.json)，然后使用既有 Bundle 组装、签名、验包和下载过程。[导出契约](../../../contracts/agent-bundle/README.md)

| 用例 | 结果 |
| --- | --- |
| 测试版本签名往返 | 使用与平台发布快照同形的 `COMMITTED`、`ACCEPTED` 来源及 `NON_PRODUCTION` 确认。以真实 Ed25519 发布信任链签发 `bundle.tar.zst`，从已验下载路径取回，使用 `BundleVerifier.verifyForRuntime` 核对原图、精确技能版本、冻结模板正文与归档标识。发布材料保留原始数据集的用例。 |
| 重复技能 | 图内两次调用的冻结记录一致时，正式导出服务的测试验证只读取一次下游技能版本。篡改第二处摘要时，返回 `BUNDLE_SKILL_CLOSURE`，拒绝发生在技能服务请求和签发之前。 |
| 技能可见性 | 图节点专用工具投影 `explicitNodeOnly: true`，同一技能有已冻结应用级引用时保留应用级工具可见性。有图节点专用工具的 AGENT 流程可使用仅具 `chat` 能力的应用模型。具有应用级工具的 AGENT 流程继续要求 `tools` 能力。 |
| 拒绝 | `CONFIRM`、`ONTOLOGY`、独立 LOOP、图循环、节点级模型覆盖和提示词、外部检索来源、技能缺少精确版本与节点引用停用技能，均在签发前拒绝。会话内只读检索声明 `memory.local-read`。 |
| CHAT 回归 | 原应用技能声明、主模型、提示词、评测文件及能力清单的顺序通过原断言。既有签名下载通过，归档篡改后下载拒绝通过。 |

用同一 M1 本机 PostgreSQL 数据库开启只读事务，按 `tenant_id='local-v12'` 和 `app_version.snapshot->>'type'='FLOW'` 查询全部历史发布版本，记录为 **0**。本轮 FLOW 证据为签名测试包及导出入口自动化测试。正式 IAM 的真实发布来源仍用 `um-assistant@3`，已发布 FLOW 的正式 IAM 端到端回执待本机有合格版本后补验。测试仅在本机进行。[真实 CHAT 来源回执](m1-local-iam-20261215.md)

改动前，6 个新增流程场景通过来源校验后统一返回 `BUNDLE_DEFINITION_UNSUPPORTED`。最终 Maven 共通过 **60 项**，含 Bundle 25 项、执行内核 7 项、应用模块 28 项，失败、异常和跳过均为 0。契约检查通过，保留现有 17 条非阻断路由目录行差异。

```powershell
node scripts/verify-contracts.mjs
mvn -o -B -ntp -pl app-management -am test '-Dtest=FrozenBundleSourceTest,BundleExportControllerTest,ReleasePinsTest,FrozenFlowExecutionTest,ReleaseTrustTest,OfflineTrustStoreTest,BundleVerificationTest,BundleRuntimeTest,BundleReleaseIdTest,BundleContentDigestTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```
