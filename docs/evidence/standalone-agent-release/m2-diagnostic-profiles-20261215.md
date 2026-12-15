# 本机诊断三档与留存验收

2026-12-15，台账事项 12 / A7 采用本机专用 WSL 网络命名空间验收。命名空间仅含回环接口且无外部路由。使用独立签名的 `host-fixture` 和本机确定性模型桩产生真实的 `MODEL_AUTH_FAILED` 运行。常规模型绑定和平台回归沿用 M2 各自回执。

| 对象 | 核对值 |
| --- | --- |
| 候选 CLI JAR | `sha256:d7b0ecabf2150c4216b80f9baec0c576246ae5a416483f1da13312ffa34a0999` |
| 本机样例 `releaseId` | `sha256:066edb1d6fb8150e796e2c0fc824584deb8d5a01432568c7f6cd503f3eacaeb1` |
| 同一失败运行 | `r_8c108cac60384a1c9f7a9baae032733e` |
| 默认脱敏包 | `sha256:b81fdbfcbfa580ffb286fa8720ffc7756c65802eb29d7461d5478597c92c2972` |
| 全量包 | `sha256:95a815383be97a38026b11ed0f282c2204188e90b3246a619b68644c5495ea61` |
| 自定义包 | `sha256:ddf3b56e69041b03b0c154a96545afb42320ffe69c5c073aa3a1e60b9f788d9a` |

| 核验项 | 实测结果 |
| --- | --- |
| 本地策略与确认 | 签名包建议 `full`，默认命令仍导出 `redacted`。未确认的 `full` 和含正文的 `custom` 均拒绝且未产生归档。未登记策略文件及另一个路径下的运行配置副本均被拒。应用将 `tool.arguments` 标为元数据时，操作者请求该未获部署授权的字段仍被拒。 |
| 逐文件凭据剔除与运行范围 | Python 逐文件复算清单大小与 SHA-256。合成认证头、Cookie、数据库连接串用户名及密码、实际测试模型密钥、宿主密钥和签名私钥均未进入导出。默认档同时省略 PII 和业务正文，其他两档只按确认及部署白名单保留正文。另一个运行的标记在三份单运行包均未出现。 |
| 分离签名与审计 | OpenSSL 独立用公钥对三份清单的 Ed25519 签名验证通过。`diagnose show` 可核对记录的操作者、档位及确认结果。批量导出的两份子包各保持独立导入格式。 |
| 留存、满额和原始证据 | 用 8192 字节上限触发 `DIAGNOSTIC_CAPACITY_REACHED`，达到上限后继续保留旧证据并暂停采集。`logs purge --before` 清理证据并解除暂停，新运行可以继续采集。已清理运行无法重新导出，原始运行状态读回一致。 |
| 诊断无业务影响 | 在生成两个原始运行后开始统计，执行三档导出、拒绝用例、审计查询和批量导出期间，模型桩请求计数增量为 0。本机隔离网段没有业务端点。 |

定向自动化核验覆盖原始输入未修改、无效与被替换的策略、自由文本与嵌套字段的凭据剔除、结果未知的写记录、旧运行的发布归属及签名包留存期。相同路径上的策略编辑在运行时重启前无法扩大导出范围。整合 Maven 复验中 Bundle 25 项、执行内核 13 项、独立运行时 43 项通过，未跳过用例。三个实际包的报告和清单均通过 v1 JSON Schema 校验。实际三档归档保存在本机忽略目录 `.local/m2/diagnostic-profiles-aead46ec`，包含合成测试数据。

```sh
mvn -o -B -ntp -pl agent-standalone -am verify
agent-runtime diagnose export --config runtime.yaml --run <runId> --profile redacted --out redacted.zip
agent-runtime diagnose export --config runtime.yaml --run <runId> --profile full --ack-sensitive-data --out full.zip
agent-runtime diagnose export --config runtime.yaml --run <runId> --profile custom --policy support.json --fields run.input --ack-sensitive-data --out custom.zip
```

配置、离线交换格式及签名覆盖范围见[诊断交换契约](../../../contracts/agent-diagnostics/README.md)。平台导入、归因和结论包沿用 M4 验收范围。
