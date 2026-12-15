# 诊断交换契约

诊断包经本机导出后通过文件交给平台。包内包含 `report.json`、`report.md` 和 `manifest.json`。操作员选定的脱敏档及文件 SHA-256 写入清单。版本 1 的报告和清单位于 [报告 Schema](report.schema.json)和[清单 Schema](manifest.schema.json)。

独立发布报告用 SHA-256 标识冻结 `releaseId` 和 `contentDigest`。平台原生报告声明 `source: platform`，可保留平台发布标识。归因使用结构化错误分类、位置和有限的上下游回执。导出器应用部署侧脱敏策略，导入器仍须检查重复路径、实际文件内容与哈希、签名及导入者的租户作用域。

独立运行时可以用 `diagnose export --config runtime.yaml --run <runId> --profile redacted --out diagnostic.zip` 导出单次运行。报告与日志只从本机保存的事件读取允许的结构化字段。默认产物带逐文件校验值，平台入口另行检查授权的导入模式。

[五类故障输入](fault-fixtures.json)用于 A8 固定场景验证，每条用例继承相同的报告基础字段。预期 Top1 由后续规则模块在实际导入后核对。[本机导出验证回执](../../docs/evidence/standalone-agent-release/m2-redacted-diagnostics-20261215.md)
