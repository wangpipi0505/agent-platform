# M4 事项 18 本机诊断归因与结论回执

2026-12-15。`feature/offline-agent-release-upgrade` 候选在本机 WSL 私有网络命名空间运行。`authority-service`、`platform-gateway`、`monitor`、客户侧独立运行时和专用 PostgreSQL 16.16 都使用本机实例。该环境只有回环接口，IPv4、IPv6 路由表为空。输入沿用 M2 四份实际诊断包和五类确定性故障金样。[事项 17 导入回执](m4-diagnostic-import-20261215.md) · [M2 三档导出](m2-diagnostic-profiles-20261215.md) · [正式发布包本机运行](m2-official-bundle-isolation-20261215.md)

## A8 归因与隔离

同一固定规则版本 `1.0.0` 从报告读取结构化错误事实。正式链路分别导入五类金样，五次 Top1 均返回预期代码，证据指向对应结构化字段并附带固定排查建议。同形平台报告另作五项规则对照，五项结果一致。

| 金样 | Top1 验收结果 | 核对的证据 |
| --- | --- | --- |
| 模型认证 401 | `AUTH_CREDENTIAL_INVALID` | 模型认证错误码、HTTP 401 |
| 工具接口 404 | `ENV_TOOL_NOT_FOUND` | 工具不可达错误码、HTTP 404 |
| 工具响应未通过 Schema | `CONTRACT_SCHEMA_VIOLATION` | 契约校验错误码、字段路径 |
| 配置偏离冻结发布 | `CONFIG_BUNDLE_MISMATCH` | 配置差异代码、摘要 |
| 工具调用超时 | `ENV_TOOL_TIMEOUT` | 超时代码、调用时长 |

`diagnostic.import.analyze` 票据绑定来源及导入编号。来源之外的主体被拒绝，另一租户看不到自己的权限范围之外的导入，详情票据无法替代归因票据。缺少结构化证据时 `top1` 为 `null`，`candidates` 为空。已有报告证据不受导入包建议影响。数据库和票据自动化使用真实 PostgreSQL、HTTP 与服务签名验证。[归因与结论契约](../../../contracts/agent-diagnostics/analysis-workbench.md)

## 原生平台运行诊断

`GET /admin/runs/{id}` 在已授权失败运行的状态响应中增量返回 `diagnosticReport` 和 `diagnosticAnalysis`。诊断投影仅复用已授权的结构化字段，继续沿用当前所有者、租户、材料范围与响应大小校验。平台冻结版本标识使用 `platform-v{appVer}`。规则和诊断导入共用 `1.0.0`。

用真实 Engine HTTP、独立 PostgreSQL 和 IAM 协议夹具执行失败流程并查询。运行所有者返回 200，`MODEL_UPSTREAM_401` 对应 Top1 `AUTH_CREDENTIAL_INVALID`，原有错误值保留，新增诊断内容未包含私有失败文本、输入或异常正文。另一租户读取返回 404。读取只用了原有两次 IAM 校验和一个 PostgreSQL 只读事务，业务端点连接计数为 0。没有冻结解释器版本、其余材料有效的历史失败运行返回 200，沿用原响应字段。

初次失败用例暴露了聚合事务已更新错误值、材料摘要依旧引用旧值的问题。修订后，在同一派发栅栏与事务中为实际变更的 `run-error` 记录摘要，读取端仍按原校验拒绝摘要失配的历史记录。[原生状态接口契约](../../../contracts/agent-diagnostics/analysis-workbench.md#平台原生诊断)

## A9 复核、结论交付与本地归档

| 核验 | 实测 |
| --- | --- |
| 来源权限及人工复核 | 首次读取显示空结论。正式 IAM 来源操作员确认故障及允许工单 `OPS-401`，生成修订 1。相同请求返回同一修订并标记重复，过期版本返回 409，来源名单外工单返回 403。 |
| 原始证据关联 | 结论签入原报告、运行、应用、冻结发布、内容摘要、原 ZIP 和清单摘要。只记录受权工单引用，工单系统调用计数为 0。 |
| 签名与下载 | 从正式网关取得 `application/zip`，核对 `X-Diagnostic-Archive-Sha256` 与实际 ZIP。下载内容包含 JSON、Markdown、逐份校验值与 Ed25519 签名。结论 ZIP SHA-256 为 `471b7bc13b2980932a58a5294b1ba0d438634f6b6092699eb1a61b90c915cc62`。 |
| 客户只读归档 | 用 M2 正式包运行产生的本机导出审计与实际原诊断 ZIP 验证引用。错误 `keyId` 和字节有变化的原诊断 ZIP 均被拒绝。可信结论成功归档，重复归档返回同一记录，`diagnose show-conclusion` 显示一致结构化结论。归档前后四份受保护 SQLite 或状态文件 SHA-256 一致。 |
| 数据库和业务出站 | 租户 A 共 9 条导入，其中 3 条签名，租户 B 共 1 条独立导入。导入审计 11 条，包括 1 次重复和 7 次显式未签名确认。TCP 计数器接受 3 次阳性校验，整轮本机业务、模型、工具探针接受连接数为 0。 |

正式链路有 **35 次状态码与响应码断言**，另有签名 ZIP 下载及客户侧正反演练。客户侧使用私有挂载命名空间，将安装副本映射到已核验的原部署配置路径。两次前置运行分别定位正式网关未透传下载摘要和副本运行路径与部署策略绑定不符。修补后重跑了整条链。

Windows Chrome 另以 M2 实际签名的 `redacted` 包完成工作台往返。已登记账号导入，查看 `AUTH_CREDENTIAL_INVALID` 的证据和建议，保存并复查工单 `OPS-401`，下载的签名 ZIP 逐字节核对并独立验签。未登记的同租户账号在报告、归因和结论三个入口均收到 403。运行、模型和技能探针新增请求为 0。[独立浏览器验收](m4-diagnostic-workbench-browser-20261215.md)

## 自动化与证据索引

- `DiagnosticPackageImportTest` 9 项，`DiagnosticAttributionTest` 13 项，`DiagnosticImportPostgresTest` 8 项，`DiagnosticConclusionArchiveTest` 4 项，合计 **34 通过、0 失败、0 异常、0 跳过**。覆盖来源权限、并发首次导入、归档校验、固定规则、修订冲突、幂等、验签、原报告绑定和归档只读。规则共用后复跑见 `.local/m4/diagnostic-conclusion-linked/isolated.log`，归档增加原 ZIP 摘要核对后在最终正式链另跑 4 项通过。
- `RunObservationStatusHttpPostgresTest` 21 项、`OwnedFlowMaterialsPostgresTest` 15 项、`FlowMaterialStatusPostgresTest` 11 项、`RunDiagnosticsTest` 7 项，合计 **54 通过、0 失败、0 异常、0 跳过**。原生链路输出位于 `.local/m4/native-diagnostics/isolated.log`，SHA-256 为 `15b0ce209ec300ca4fe72ef1b7df3efce32f978c0f872e659be5305c895b56ab`。首次合法状态被拒绝见 `missing-run-error-material.log`。第一次扩充复跑补齐两个专用测试库及已有的只读父材料查询后通过。
- 最终正式链路原始日志及脚本位于 `.local/m4/diagnostic-conclusion-final/`。`formal.log` SHA-256 为 `e19d3de138d6d110a5ee13024821b3afb2e897c0c2e974b8d0559b53d7dce462`，`verify-formal-18.py` 为 `99e2b0e26055b90d5fe4c96abccd472bf01f177198ac649baf46d10474417ff6`，`formal-source.tar` 为 `147cf5abadd0d4257141f9fdd0592256acc94363cc0740fafdfdcd75e384c88a`。

```sh
mvn -o -B -ntp -pl authority-service,platform-gateway,monitor,agent-standalone -am -DskipTests package
mvn -o -B -ntp -pl monitor,agent-standalone -am -Dtest=DiagnosticPackageImportTest,DiagnosticAttributionTest,DiagnosticImportPostgresTest,DiagnosticConclusionArchiveTest -Dsurefire.failIfNoSpecifiedTests=false test
mvn -o -B -ntp -pl engine-runtime -am -Dtest=RunObservationStatusHttpPostgresTest,OwnedFlowMaterialsPostgresTest,FlowMaterialStatusPostgresTest,RunDiagnosticsTest -Dsurefire.failIfNoSpecifiedTests=false test
```
