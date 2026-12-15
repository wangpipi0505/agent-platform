# Bundle v1 实施契约

平台发布来源只读绑定已有版本和评测。清单用 `source.versionNo`、`candidateSha256`、`semanticDigest` 和 `publishRequestNo` 或 `publishPinId` 表达来源。平台的两个 SHA-256 继续沿用裸十六进制格式，交付包中的摘要和指纹用 `sha256:` 前缀。

- [Bundle 清单](bundle.schema.json)。验证器检查档位能力与版本范围，`maxVersion` 精确版本含上界，`N.x` 按相同主版本匹配。按 UTF-8 字节序排列文件路径并检查路径唯一。相对路径、压缩包条目和随附文件校验以真实交付根目录为界。`artifacts[].contentDigest` 绑定实际制品内容，`artifacts[].sha256` 绑定交付文件字节，`location.kind` 区分包内和随附文件。`smoke.cases` 只引用随签名清单保护的用例文件。
- [模型要求](model-requirements.schema.json)。每个 `slotId` 对应执行定义中的一个模型用途，同一 ID 只出现一次。`um-assistant@3` 的主执行槽使用 `chat`、`tools`。只有定义本身声明最小上下文要求时才写 `minContextTokens`。部署通过 `runtime.yaml` 选择连接，平台端点、供应商实际模型名及鉴权材料留在各自配置域。
- [发布信任清单](release-trust.schema.json)。使用 `Ed25519`，公钥用标准 Base64 编码的 DER SubjectPublicKeyInfo，指纹取这些 DER 字节的 SHA-256。`release-trust.sig` 和 `signatures/bundle.sig` 使用分离的 64 字节签名，覆盖各自的最终 JCS UTF-8 字节。预置信任根和发布公钥由独立渠道管理。[RFC 8410](https://www.rfc-editor.org/rfc/rfc8410.html#section-4) · [RFC 8032](https://www.rfc-editor.org/rfc/rfc8032.html#section-5.1)

信任验证须检查 `keyId` 唯一、指纹、公钥类型、UTC 时钟及两个有效区间。`ACTIVE` 可签发和验签，`VERIFY_ONLY` 仅验签，`REVOKED` 拒绝。被吊销的 ID 须保留在后续清单，可信版本独立于应用安装和回滚。拒绝版本回退及相同版本的内容冲突。

`contentDigest` 对 `{schemaVersion,appCode,files,artifacts}` 做 JCS，再计算带 `sha256:` 前缀的 SHA-256。`files` 选取 `app/`、`prompts/`、`skills/`、`models/`、`policies/`、`ui/`、`diagnostics/`、`smoke/` 和 `evals/baseline/`，保留 `path`、`size`、`sha256`，按路径 UTF-8 字节序排列。`artifacts` 保留 `artifactId`、`type`、`contentDigest`，按 `artifactId` 的 UTF-8 字节序排列。`evals/reports/`、`sbom/` 和归档交付位置通过最终签名保护。`releaseId` 在删除顶层 `releaseId` 字段后重新做 JCS 并计算 SHA-256，签名覆盖含 `releaseId` 的最终字节。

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
