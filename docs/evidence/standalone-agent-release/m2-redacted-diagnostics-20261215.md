# 本机脱敏诊断导出回执

2026-12-15，事项 12 完成 `redacted` 档的单运行导出。样本沿用[宿主本机实测](m2-local-host-20261215.md)生成的 SQLite 记录，运行由独立进程经实际外部模型 `deepseek-flash` 完成。导出在只包含 `lo` 的本机网络命名空间执行，业务端点及模型请求为零。

| 核验项 | 本机结果 |
| --- | --- |
| 归档与回执 | ZIP 内含 `report.json`、`report.md`、`logs/run.jsonl`、`config/runtime.json`、`manifest.json`。独立复算四个材料的大小和 SHA-256，与清单一致。归档 SHA-256 为 `sha256:b310f8b1f8b35a66fdbd0ad615980c2517c46289830384c40a9cfc41113388b4`。 |
| 同源和范围 | 报告运行标识与 SQLite 一致。日志对应单轮的起始、用户消息、助手消息及结束四条事件。逐文件扫描未检出原始输入和宿主用户标识。 |
| 拒绝用例 | 同名归档拒绝覆盖。跨租户运行标识被拒。含合成认证头、个人邮箱和业务输出的测试只导出固定结构，原始事件保留。三档完整功能待后续验收。 |
| 回归 | Java 21 运行 `mvn -o -B -ntp -pl agent-standalone -am verify`，Bundle 25 项、内核 7 项、独立运行时 13 项，合计 45 项通过。契约检查通过。 |
| 事项 17/18 准备 | [诊断交换契约](../../../contracts/agent-diagnostics/README.md)提供报告和清单 Schema 及五类故障固定输入。使用实际 JSON Schema 校验器通过 13 项，包括五个固定输入、六个格式边界及实际归档中的报告和清单。归因规则、平台导入与签名结论包按后续依赖验收。 |

```sh
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar \
  diagnose export --config runtime.yaml --run <runId> --profile redacted --out diagnostic.zip
```

A7 后续补齐部署方策略、`full` 与 `custom` 敏感确认及逐文件校验、容量留存与写入故障样本。此回执覆盖默认脱敏档。
