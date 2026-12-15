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

[五类故障输入](fault-fixtures.json)用于 A8 固定场景验证，每条用例继承相同的报告基础字段。预期 Top1 由后续规则模块在实际导入后核对。[本机诊断三档与留存回执](../../docs/evidence/standalone-agent-release/m2-diagnostic-profiles-20261215.md)
