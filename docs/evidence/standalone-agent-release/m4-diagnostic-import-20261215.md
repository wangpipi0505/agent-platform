# M4 事项 17 本机诊断导入验收

2026-12-15。在 `feature/offline-agent-release-upgrade` 本机验证通过。正式链路启动 `authority-service`、`platform-gateway`、`monitor` 及专用 PostgreSQL 16.16，证据和代码均来自本分支候选。WSL 私有网络命名空间只有回环接口，IPv4 和 IPv6 路由列表为空。身份目录使用本机测试身份，签发、交换、验签及授权复核使用实际服务。检查范围为事项 17 的导入、完整性、来源信任、租户隔离和审计。A8 根因排序与 A9 结论交付随事项 18 验收。

## 信任与存储

- 正式门户委托票据绑定当前租户、主体、登记来源、归档摘要和未签名确认值，读取委托另绑定导入编号。诊断管理员和操作员由部署方在对应租户来源登记 IAM 主体 ID。额外目录角色和自报身份头无法授予这项权限。正式 IAM 继续使用既有角色隔离，监控服务只根据已验主体及来源名单决定权限。
- 签名使用来源登记的 Ed25519 公钥校验 `manifest.json` 原始字节，逐文件 CRC、长度、SHA-256 及报告和清单 Schema 均校验。导入 ZIP 在内存中处理。收下后保留原始 ZIP、清单、结构化报告及签收回执。
- `V507` 在真实 PostgreSQL 生效。同一租户与来源中，同一原始清单的 SHA-256 指向一个导入编号。并发、重提和换 ZIP 包装仍分别校验，归档与首次签收保持原值。已接受的重复重提独立留审计。跨租户和同租户内跨来源查询返回同一 404。[诊断交换与部署契约](../../../contracts/agent-diagnostics/README.md#平台导入)

## 正式 IAM 链路回执

| 核验 | 本机实测 |
| --- | --- |
| 三档已签包与实际版本样包 | 实际 M2 的 `redacted`、`full`、`custom` 三包均 HTTP 200，显示 `SIGNED` 并保留逐包摘要。正式 `um-assistant@3` 在隔离运行后生成的未签名包显式确认后为 HTTP 200，显示 `UNSIGNED_CONFIRMED`。报告读取回到冻结发布 `sha256:8c8f0e13c0c54529991260b6a4deeb29ff248fbcbd55b387ebef707de5e79e14`。 |
| 重复与同租户证据 | 同一个原 ZIP 再传 HTTP 200，`importId` 不变，`duplicate=true`，授权读取展示结构化报告及四份文件校验记录。同租户换另一个已登记来源时读取 HTTP 404。 |
| 入口拒绝 | 目录带有诊断管理员标签但未登记的主体 HTTP 403 `DIAGNOSTIC_ROLE_REQUIRED`。伪造租户和用户头 HTTP 403 `SYS-AUTH-403`。直接将门户票据发给 `monitor` HTTP 401。 |
| 完整性拒绝 | 改动一个材料后 HTTP 400 `DIAGNOSTIC_FILE_DIGEST_MISMATCH`。改动签名且传入未签名确认仍 HTTP 400 `DIAGNOSTIC_SIGNATURE_INVALID`。 |
| 未签名权限 | 来源管理员未确认时 HTTP 409，操作员确认时 HTTP 403，来源配置禁止未签名时管理员也收到 HTTP 403。只有获准来源管理员显式同意才签收。 |
| 第二租户 | 使用同一个本机真实签发服务的第二租户配置获取新会话，沿用正在运行的网关、监控服务和数据库。读取第一租户导入 HTTP 404，使用第一租户登记签名密钥 HTTP 403。第二租户可使用已登记的同名来源导入及读取自己的未签名包，生成独立导入编号。 |
| 数据库与业务出站 | 租户 A 四条导入，其中三条有签名。租户 B 一条未签名导入。共六条审计，包括一条重复和两条未经签名确认记录。将 App、Engine、Model、Skill 地址统一指向本机 TCP 计数探针。阳性探测接受一次，整轮业务端点接受连接数为 0。 |

正式链路 **20 个 HTTP 用例全部符合预期**。其中 9 个成功响应，11 个拒绝响应。实际归档的 SHA-256 如下。[M2 三档导出](m2-diagnostic-profiles-20261215.md) · [正式 M1 包本机执行](m2-official-bundle-isolation-20261215.md)

| 样包 | SHA-256 |
| --- | --- |
| 签名 `redacted` | `b81fdbfcbfa580ffb286fa8720ffc7756c65802eb29d7461d5478597c92c2972` |
| 签名 `full` | `95a815383be97a38026b11ed0f282c2204188e90b3246a619b68644c5495ea61` |
| 签名 `custom` | `ddf3b56e69041b03b0c154a96545afb42320ffe69c5c073aa3a1e60b9f788d9a` |
| `um-assistant@3` 未签名包 | `6cb5e4b46cce5aa48801b2ed3c7539e5d853c34319701e5584e150bb0856ced8` |

## 自动化与复跑

- `DiagnosticPackageImportTest` 9 项验证归档及逐文件摘要、路径穿越、大小写别名和重复项、符号链接、截断、中央目录与本地路径对照、解压上限、清单/报告 Schema、精确原始字节验签、来源公钥及名单隔离。
- `DiagnosticImportPostgresTest` 6 项使用真实 PostgreSQL 和实际 monitor HTTP 服务，以独立 RS256 协议夹具核对并发幂等、重新包装、只读证据、未签名确认、票据和归档绑定、租户与来源隔离。原样使用 M2 四份实际诊断包。共 **15 通过、0 失败、0 异常、0 跳过**。
- 原 `monitor` 范围复跑 `OperationsRulesTest` 7 项、`EvaluationAssertionsTest` 13 项、`DatasetHttpTest` 3 项、`EvaluationSemanticDigestTest` 7 项和 `EvaluationDelegationTest` 2 项，共 **32 通过、0 失败、0 异常、0 跳过**。首次缺少本机旧 dev-hmac 组的 `AGENT_DEV_AUTH=true`，引发测试启动异常，在同一隔离环境补齐测试配置后重跑。

```sh
mvn -o -B -ntp -pl authority-service,platform-gateway,monitor -am -DskipTests package
mvn -o -B -ntp -pl monitor -am -Dtest=DiagnosticPackageImportTest,DiagnosticImportPostgresTest -Dsurefire.failIfNoSpecifiedTests=false test
mvn -o -B -ntp -pl monitor -am -Dtest=EvaluationSemanticDigestTest,EvaluationAssertionsTest,OperationsRulesTest,EvaluationDelegationTest,DatasetHttpTest -Dsurefire.failIfNoSpecifiedTests=false test
```

原始输出、脚本和 XML 位于本工作树 `.local/m4/diagnostic-monitor/`。正式链见 `formal.log` 和 `formal/` 服务输出。正式源码归档 SHA-256 为 `758514aef330fc2c14e6253a29da994ac11718e45cf35ee22c52411fb7af0fbe`，正式脚本 SHA-256 为 `51b01c28a5ea5e24536f34935f4bb4ee0a68fcfa538b5454e0b9b3487ac32c7c`。单独复跑见 `isolated.log`、`regression.log` 及原始 XML。

首次加载旧 M1 启动辅助脚本触发了它原有的本机候选启动，更新了 `.local/m1-iam-local/` 中的服务进程日志。该进程已经终止，正式复跑只加载辅助定义，并在 M4 独立目录记录。M1 原签发归档、交接收据与验收脚本回执继续沿用锁定件。本次验收使用本机隔离环境，E2 未访问。[M1 交接](m1-local-iam-20261215.md#锁定的交接材料)
