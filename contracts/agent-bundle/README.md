# Bundle v1 实施契约

平台发布来源只读绑定已有版本和评测。清单用 `source.versionNo`、`candidateSha256`、`semanticDigest` 和 `publishRequestNo` 或 `publishPinId` 表达来源。平台的两个 SHA-256 继续沿用裸十六进制格式，交付包中的摘要和指纹用 `sha256:` 前缀。

- [Bundle 清单](bundle.schema.json)。验证器检查档位能力与版本范围，`maxVersion` 精确版本含上界，`N.x` 按相同主版本匹配。按 UTF-8 字节序排列文件路径并检查路径唯一。相对路径、压缩包条目和随附文件校验以真实交付根目录为界。`artifacts[].contentDigest` 绑定实际制品内容，`artifacts[].sha256` 绑定交付文件字节，`location.kind` 区分包内和随附文件。`smoke.cases` 只引用随签名清单保护的用例文件。
- [模型要求](model-requirements.schema.json)。每个 `slotId` 对应执行定义中的一个模型用途，同一 ID 只出现一次。`um-assistant@3` 的主执行槽使用 `chat`、`tools`。只有定义本身声明最小上下文要求时才写 `minContextTokens`。部署通过 `runtime.yaml` 选择连接，平台端点、供应商实际模型名及鉴权材料留在各自配置域。
- [发布信任清单](release-trust.schema.json)。使用 `Ed25519`，公钥用标准 Base64 编码的 DER SubjectPublicKeyInfo，指纹取这些 DER 字节的 SHA-256。`release-trust.sig` 和 `signatures/bundle.sig` 使用分离的 64 字节签名，覆盖各自的最终 JCS UTF-8 字节。预置信任根和发布公钥由独立渠道管理。[RFC 8410](https://www.rfc-editor.org/rfc/rfc8410.html#section-4) · [RFC 8032](https://www.rfc-editor.org/rfc/rfc8032.html#section-5.1)

信任验证须检查 `keyId` 唯一、指纹、公钥类型、UTC 时钟及两个有效区间。`ACTIVE` 可签发和验签，`VERIFY_ONLY` 仅验签，`REVOKED` 拒绝。被吊销的 ID 须保留在后续清单，可信版本独立于应用安装和回滚。拒绝版本回退及相同版本的内容冲突。

`contentDigest` 对 `{schemaVersion,appCode,files,artifacts}` 做 JCS，再计算带 `sha256:` 前缀的 SHA-256。`files` 选取 `app/`、`prompts/`、`skills/`、`models/`、`policies/`、`ui/`、`diagnostics/`、`smoke/` 和 `evals/baseline/`，保留 `path`、`size`、`sha256`，按路径 UTF-8 字节序排列。`artifacts` 保留 `artifactId`、`type`、`contentDigest`，按 `artifactId` 的 UTF-8 字节序排列。`evals/reports/`、`sbom/` 和归档交付位置通过最终签名保护。`releaseId` 在删除顶层 `releaseId` 字段后重新做 JCS 并计算 SHA-256，签名覆盖含 `releaseId` 的最终字节。

lite 的 `tool.document.docx` 要求与启用的 DOCX 技能一致。验包检查注册版本与契约摘要、multipart 文件映射及定向相对路径。部署服务源和私钥引用由本机运行时配置提供。[离线 DOCX 契约](../agent-runtime/offline-docx.md)

`BundleVerifier` 在解析前约束 UTF-8 和重复键，验签后逐项核对清单路径和现场字节，绑定历史评测候选和本次 smoke 的内容摘要。归档和随附文件按交付根校验。当前通用验包支持 `file`、`binary`、`flow`、`algorithm` 的实际字节摘要，OCI 镜像交付需要对应制品适配器。

用 `node scripts/verify-contracts.mjs` 和 `mvn -pl agent-bundle -am test` 复算[附录 D 标识向量](release-id-vectors.json)及[内容摘要向量](content-digest-vector.json)。JCS 的规范化约束见 [RFC 8785](https://www.rfc-editor.org/rfc/rfc8785.html)。

使用 Java 21 构建并离线验包。`root.pub` 是通过可信渠道预置的根公钥，`trust-state` 是与应用目录及快照分离的受保护持久目录。交付物提供信任清单和签名，单独更新时使用 `bundle trust-update`。轮换后以最新已导入的清单验旧包。

```sh
mvn -pl agent-bundle -am package
java -jar agent-bundle/target/agent-bundle-0.1.0-SNAPSHOT-cli.jar bundle trust-update \
  --trust-root root.pub --trust-state trust-state \
  --trust-list release-trust.json --trust-signature release-trust.sig
java -jar agent-bundle/target/agent-bundle-0.1.0-SNAPSHOT-cli.jar bundle verify \
  --bundle bundle.tar.zst --delivery-root . --trust-root root.pub --trust-state trust-state \
  --archive-sha256 "sha256:${ARCHIVE_SHA256}"
```

## 平台版本导出

部署方显式启用 `agent.bundle.enabled`。签发和下载从正式 IAM 门户进入，当前主体需有对应 App 的 `agent.publish` 权限。请求和服务间转发均绑定 `appCode`、`versionNo`、`candidateSha256`。

| 方法和路径 | 输入与返回 |
| --- | --- |
| `POST /admin/apps/{code}/versions/{versionNo}/bundles` | 查询参数 `candidateSha256` 为 64 位小写十六进制。可选 JSON `{"profile":"lite"}`，可选档位为 `lite`、`full`。成功回执标识来源环境、发布号、报告 ID、`contentDigest`、`releaseId`、归档 SHA-256、信任版本、根公钥指纹和可下载文件名。 |
| `GET /admin/apps/{code}/versions/{versionNo}/bundles/{releaseDigest}/{filename}` | 同一候选查询参数及去掉 `sha256:` 前缀的 `releaseDigest`。文件名固定为 `bundle.tar.zst`、`release-trust.json`、`release-trust.sig`、`SHA256SUMS` 之一。以当前公钥清单和原回执复验后返回附件。 |

导出器支持已发布 CHAT 和符合独立运行时约束的已发布 FLOW。两类定义均使用一个已冻结的应用模型用途、内嵌或已冻结模板提示词，以及精确版本的已注册同步 HTTP 技能。技能保留原方法、相对路由、输入输出契约、访问守卫及执行语义。实际端点和凭据由部署方通过 `endpointRef` 和 `secretRef` 绑定。接受评测和数据集来自同一候选，测试环境确认的 DEMO 结论在发布目标为 `NON_PRODUCTION` 时可用于验证。导出 dry-run 复读组装后的材料并生成内容摘要绑定回执。运行时 smoke 由安装候选执行。

FLOW 在签名前使用独立运行时的共用内核校验 [Graph v1.0](../agent-runtime/frozen-flow.md)，归档保留发布快照中的原图。导出逐项核对应用和节点的技能引用。同一技能多次出现时，只有 `version`、`skillVersionId` 和 `sha256` 一致才按一份技能制品交付。仅由图节点引用的启用技能在 `app/definition.json` 的 `config.skillRefs` 中标记 `explicitNodeOnly: true`。图节点可在宿主授权和副作用确认后调用，模型的工具选择不包含这些技能。应用级引用仍可进入模型工具选择，具体范围由宿主授予确定。

FLOW 的模型节点共用一个应用主模型和可直接使用的系统提示词。节点模型覆盖、节点独立提示词、需要渲染或输出约定的应用模板、`CONFIRM`、`ONTOLOGY`、独立 LOOP 和图循环在签名前拒绝。检索仅使用会话内只读端口。平台服务、未实现的适配器、外部检索来源或未闭包制品均拒绝导出。

## M1 至 M2 安装交接

| 状态 | 进入条件和失败处置 |
| --- | --- |
| 待验证 | 取得归档、回执、当前信任列表及分离签名，通过已有可信渠道取得根公钥。核对验收提交、归档 SHA-256 与 `releaseId`。 |
| 已验证 | 当前信任根和公钥授权有效，档位及版本相容，清单、所有文件和随附材料完整。拒绝、过期或文件缺失时停止，保持既有激活指针。 |
| 已暂存 | 运行时将已验内容写入独立暂存目录，在该目录初始化状态库、读取部署绑定，再复验实际文件。写入或迁移失败回收本次暂存。 |
| 自检通过 | 用只读或 mock 自检，记录目标档、实际结果及唯一发布标识。失败时回收本次暂存。 |
| 已激活 | 原子切换当前指针，保留已核验的前一发布和状态恢复材料。回滚沿用当前信任；回滚材料不满足时保持只读并人工核对。 |

交接材料保留目标档、可信根的独立获取方式、验包命令和用例。独立验包 CLI 从“待验证”走到“已验证”，随后状态由安装运行时接手。
