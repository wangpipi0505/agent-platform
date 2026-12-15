# 诊断交换契约

诊断包经本机导出后通过文件交给平台。包内包含 `report.json`、`report.md` 和 `manifest.json`。操作员选定的脱敏档及文件 SHA-256 写入清单。版本 1 的报告和清单位于 [报告 Schema](report.schema.json)和[清单 Schema](manifest.schema.json)。

独立发布报告用 SHA-256 标识冻结 `releaseId` 和 `contentDigest`。平台原生报告声明 `source: platform`，可保留平台发布标识。归因使用结构化错误分类、位置和有限的上下游回执。导出器应用部署侧脱敏策略，导入器仍须检查重复路径、实际文件内容与哈希、签名及导入者的租户作用域。

## 独立运行时

```text
agent-runtime diagnose list --config runtime.yaml --status failed --since 2026-12-01
agent-runtime diagnose export --config runtime.yaml --run <runId> --out redacted.zip
agent-runtime diagnose export --config runtime.yaml --run <runId> --profile full --ack-sensitive-data --out full.zip
agent-runtime diagnose export --config runtime.yaml --run <runId> --profile custom --policy support.json --fields run.input --ack-sensitive-data --out custom.zip
agent-runtime diagnose show <reportId> --config runtime.yaml
agent-runtime logs purge --config runtime.yaml --before 2026-12-01
```

- `redacted` 是默认档。报告和日志保留结构化运行及确认事实。正文、会话属主、工具参数和结果直接由投影省略。
- `full` 增加步骤时间线，并按部署配置的 `diagnostics.fullFields` 保留正文。可保留的字段为 `run.input`、`run.output`、`tool.arguments` 和 `tool.result`，正文位于 `logs/bodies.json`。
- `custom` 通过部署方登记的[策略文件](deployment-policy.schema.json)选择正文。操作者可以用 `--fields` 收窄策略范围。签名 Bundle 声明可以提高字段敏感级别，应用声明无法增加部署允许的字段。
- `full` 和保留正文的 `custom` 在写包前显示告警并要求确认。无交互环境使用 `--ack-sensitive-data`。本地审计保存操作人、档位、策略和确认决定。各档剔除凭据，无法可靠处理的可选片段在打包前省略。
- `--last <数量>` 支持最多 20 项，输出含 `batch.json` 和可分别导入的脱敏子包。每个子包仍使用单运行报告和清单格式。

部署方在本机运行配置登记策略路径和文件 SHA-256。路径相对于 `runtime.yaml`。运行时启动时将配置实际路径和敏感导出设置摘要绑定到证据库。配置副本无法授予新的导出范围，部署方在原路径修改批准范围后，通过重启应用新策略。策略文件示例为 `{"schemaVersion":1,"policyId":"local-support","fields":["run.input"]}`。

```yaml
diagnostics:
  enabled: true
  retentionDays: 30
  maxEvidenceBytes: 8388608
  maxTotalBytes: 5368709120
  fullFields: [run.input, run.output]
  customPolicies:
    - file: support.json
      sha256: sha256:<策略文件摘要>
  signing:
    keyId: local-diagnostics
    secretRef: file:diagnostic-ed25519.key
```

`signing` 为可选配置。引用保存一行 Base64 编码的 Ed25519 PKCS#8 私钥。分离签名覆盖压缩包中原样保存的 `manifest.json`；业务材料逐文件 SHA-256 由清单覆盖。

诊断证据与审计保存在部署根下的独立 SQLite 库。部署方按本地存储合规要求配置磁盘加密与访问权限。容量限制计入留存证据字节，需另外预留 SQLite 元数据开销。满额时暂停采集并告警。超过留存期的记录从查询与导出隐藏，`logs purge --before` 显式删除诊断证据并解除容量暂停，业务会话、发布数据和写记录库继续由原各自流程管理。只给日期时采用 UTC 零点。

## 平台导入

- 上传使用 `POST /admin/diagnostics/sources/{sourceId}/imports?archiveSha256=<64位小写十六进制>`，请求体为原始 `application/zip` 字节。管理员确认未签名包时同时传入 `confirmUnsigned=true`。省略时为 `false`。
- 读取使用 `GET /admin/diagnostics/sources/{sourceId}/imports/{importId}`。读取返回签收元数据、结构化 `report` 和逐文件校验清单 `files`。另一租户、另一来源及不存在记录均返回 `404 DIAGNOSTIC_IMPORT_NOT_FOUND`。
- 网关签发给 `monitor` 的门户委托票据绑定来源、归档 SHA-256 和未签名确认值。读取票据绑定来源及 `di_` 导入编号。`monitor` 从实时授权提取租户和主体 ID。当前租户来源的诊断管理员和操作员可导入及读取，权限以该来源登记的主体名单为准。
- 平台部署方通过 `agent.diagnostics.sources-file` 或环境变量 `AGENT_DIAGNOSTICS_SOURCES_FILE` 配置[来源注册文件](import-sources.schema.json)。文件保存 `tenantId`、`sourceId`、允许的 `appCodes`、诊断签名 `signingKeys`、管理员 `administrators` 和操作员 `operators`。两个名单均填写 IAM 主体 ID，按原值匹配。空名单拒绝操作，缺少来源时请求返回 404。每把 Ed25519 公钥属于一个租户来源，支持为同一来源登记多把公钥。公钥采用 Base64 的 X.509 SubjectPublicKeyInfo。配置更新以重启后的注册内容为准。诊断验签直接使用此注册文件中的公钥。Bundle 信任归其安装器维护。
- 已签名报告须使用来源注册的密钥并通过原始 `manifest.json` 字节的 Ed25519 验签。签名无效、缺失签名附件或签名密钥未登记时拒绝。未签名包逐文件校验后，由名单中的诊断管理员在允许未签名的来源显式确认，回执标为 `UNSIGNED_CONFIRMED`。来源可通过 `allowUnsigned=false` 禁用；未指定时为 `true`。

以下登记允许 `support-admin` 查看该来源并确认导入未签名包。签名来源在 `signingKeys` 登记 `keyId` 和 `publicKey` 后启用对应公钥验证。

```json
{
  "schemaVersion": 1,
  "sources": [{
    "tenantId": "tenant-example",
    "sourceId": "customer-site",
    "appCodes": ["um-assistant"],
    "administrators": ["support-admin"],
    "operators": ["support-operator"],
    "allowUnsigned": true,
    "signingKeys": []
  }]
}
```

`monitor` 检查本地 ZIP 记录与中央目录、条目路径及文件类型、清单和报告 JSON Schema、归档及各材料长度和 SHA-256。压缩文件最大 32 MiB，解压总计最大 64 MiB，最多 64 个普通文件，报告和清单上限分别为 8 MiB、256 KiB。条目按规范相对路径识别，拒绝重名、大小写别名、路径穿越和符号链接。材料在内存校验，原始归档作为 PostgreSQL 只读证据留存。

同一租户和来源下，相同清单原始字节的 SHA-256 对应同一个导入编号。再次导入仍重新校验权限、信任和归档，成功重复提交返回原始签收摘要及 `duplicate=true`，并留下附有此次归档摘要的审计记录。回执字段为 `importId`、`sourceId`、`reportId`、`profile`、`trust`、`keyId`、`archiveSha256`、`manifestSha256`、`importedAt`、`duplicate`。已签名的 `trust` 为 `SIGNED`。业务端点的出站连接计数应为零。

| 状态 | 诊断响应 |
| --- | --- |
| 400 | 归档、报告、文件长度与摘要或签名校验失败。 |
| 403 | 当前诊断角色、来源指定应用、登记公钥或未签名导入策略不允许。 |
| 404 | 诊断来源或导入记录无法在当前租户作用域内读取。 |
| 409 | `DIAGNOSTIC_UNSIGNED_CONFIRMATION_REQUIRED`。有权导入的管理员须明确确认。 |
| 413 | 归档超过上传、展开或文件数限制。 |
| 415 | 上传媒体类型须为 `application/zip`。 |

[五类故障输入](fault-fixtures.json)用于 A8 固定场景验证，每条用例继承相同的报告基础字段。固定规则在实际导入后核对 Top1 和证据。平台原生状态响应使用同一报告与归因规则。来源操作员可复核并签出结论，客户使用独立运行时只读归档。[归因、结论与归档契约](analysis-workbench.md) · [本机诊断三档与留存回执](../../docs/evidence/standalone-agent-release/m2-diagnostic-profiles-20261215.md)
