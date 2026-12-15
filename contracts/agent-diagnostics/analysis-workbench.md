# 平台诊断归因

部署方将管理台深链 `#/diagnostics` 提供给已登记的诊断来源管理员和操作员。页面要求已验证的平台会话，导入、读取、标注及导出均由 Monitor 按所选租户和来源逐次授权。

`GET /admin/diagnostics/sources/{sourceId}/imports/{importId}/analysis` 返回[归因结果](attribution.schema.json)。请求使用门户委托，动作 `diagnostic.import.analyze` 绑定同一来源及导入编号。监控服务按正式 IAM 票据的租户和主体，以及来源管理员、操作员名单查询已验证报告。未登记的主体返回 403，跨租户或跨来源记录返回 404。响应使用 `Cache-Control: no-store`。

固定规则版本 `1.0.0` 用同一算法读取独立运行时报告和同形平台报告。规则取已核验报告的结构化错误码、组件及 HTTP 状态、契约字段路径、配置摘要和时长。证据返回指向报告的 JSON Pointer 与对应校验后标量。置信度由匹配条件和出现位置决定，同分使用固定规则顺序。缺乏结构化依据时返回 `top1: null` 和空 `candidates`。部署方自定义规则仅在本地生效，导入报告中的建议与任何材料均无法改变平台规则。

| 验收输入 | Top1 |
| --- | --- |
| 模型认证 401 | `AUTH_CREDENTIAL_INVALID` |
| 工具接口 404 | `ENV_TOOL_NOT_FOUND` |
| 工具数据违反 Schema | `CONTRACT_SCHEMA_VIOLATION` |
| 配置与发布预期不一致 | `CONFIG_BUNDLE_MISMATCH` |
| 工具调用超时 | `ENV_TOOL_TIMEOUT` |

报告中的自由文本、凭据与业务正文始终以原档权限管理。归因候选只携带结构化匹配证据和固定建议。归因请求的业务端点出站计数为零。[五类故障金样](fault-fixtures.json)

## 平台原生诊断

门户原有 `GET /admin/runs/{id}` 状态接口可向已授权的失败运行返回 `data.diagnosticReport` 与 `data.diagnosticAnalysis`。两个字段由同一次带租户、主体和运行权限校验的只读响应生成。报告符合 [diagnostic-report v1](report.schema.json)，标记 `source=platform`、`app.releaseId=platform-v{appVer}`、`runtime.profile=full`，从冻结版本引用中填写 `runtime.version`。`createdAt` 记录诊断被读取的时间。原生归因由相同规则生成 `rulesVersion`、`top1` 和 `candidates`。

投影只读取状态响应里已有的结构化错误码及满足格式的组件标识、HTTP 状态、契约字段、摘要、时长。私有文本、请求参数、正文和凭据均在该投影之外。旧状态字段保留。成功和进行中的运行、缺失冻结版本或结构化错误码的历史运行、以及接近状态响应大小上限的请求沿用现有响应形状。此入口没有另行取数、重跑或提交修复操作。

引擎配置 `agent.diagnostics.platform-projection.enabled` 默认启用原生诊断投影。部署时可设置 `AGENT_DIAGNOSTICS_PLATFORM_PROJECTION_ENABLED=false` 并重启引擎，状态接口随后省略诊断报告和归因增量。业务状态、原始错误、只读查询和授权校验沿用同一响应路径。

## 人工结论和工单

同一导入编号下，`GET /admin/diagnostics/sources/{sourceId}/imports/{importId}/conclusion` 读取最新复核结论。返回字段为 `importId`、`revision`、`conclusion`、`duplicate`。首次读取为 `revision: 0`、`conclusion: null`。注册在来源下的诊断管理员和操作员可以读取及提交。每次提交新版本固定当时的规则版本和归因候选。

`PUT` 同一路径接受 JSON 请求。使用 `requestId` 识别同一操作，`expectedRevision` 为操作者看到的当前版本。门户票据将请求编号、期望版本及结构化 JSON 摘要绑定到同一导入记录。相同请求原样重提返回原版本，变更内容后沿用请求编号或使用过期修订均返回 409。

```json
{
  "requestId": "assessment-01",
  "expectedRevision": 0,
  "assessment": "CONFIRMED",
  "candidateCode": "AUTH_CREDENTIAL_INVALID",
  "note": "部署侧核对模型凭据。",
  "workOrderRef": "OPS-401"
}
```

标注状态支持 `CONFIRMED` 和 `NEEDS_REVIEW`。确认时选定当前候选或填写人工结论。工单字段可省略，填写时必须在该租户来源的 `workOrderRefs` 名单中登记。工单以不透明引用保存和展示，处理过程对工单服务的出站计数为零。

## 签名结论包与客户归档

- `GET /admin/diagnostics/sources/{sourceId}/imports/{importId}/conclusion/exports/{revision}` 导出冻结版本，企业门户委托绑定来源、导入编号和结论版本。回执提供 ZIP 附件及 `X-Diagnostic-Archive-Sha256`。
- 包含 [`conclusion.json`](conclusion.schema.json)、`conclusion.md`、[`manifest.json`](conclusion-manifest.schema.json)、`manifest.sig`。原始清单字节使用平台结论 Ed25519 密钥签名，另有两份正文的长度和 SHA-256。结论携带报告编号、运行编号、冻结发布与内容摘要、原始 ZIP 与清单摘要。人读版展示已选根因、规则建议和工单引用，结构化版保留人工备注。
- 平台配置 `agent.diagnostics.conclusion-signing.key-id` 和 `agent.diagnostics.conclusion-signing.private-key-file`。私钥文件支持 Ed25519 PKCS#8 PEM 或一行 Base64；客户侧通过人工受信渠道取得对应的 X.509 公钥和 keyId。
- 客户归档使用与平台首次签收摘要一致的原始诊断 ZIP 及本机导出审计。ZIP 和清单摘要、报告及运行编号、应用和冻结发布均须一致。归档保存在独立的 `diagnostic-conclusions/` 目录，运行时以只读方式查看已验证的结论，业务调用计数为零。
