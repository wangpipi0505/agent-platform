# 离线 DOCX 配置与文件边界

lite 使用签名 Bundle 的 `tool.document.docx` 装载已冻结的 `doc_docx_read` 和 `doc_docx_write`。`skills/<code>.json` 保留确定的 POST 路径、输入输出 Schema、multipart 文件映射、读写和确认属性。写版只允许同源的生成回执查询和文件 GET。`documentSource` 保存平台已冻结的 `skillVersionId` 和契约 SHA-256。服务源、部署签发身份及密钥由本机配置管理。

## 独立部署信任

`runtime.yaml` 为文档技能声明一个服务源。HTTP 仅允许显式回环地址，其他地址使用证书可校验的 HTTPS。

```yaml
documentToolkit:
  origin: http://127.0.0.1:18087
  issuer: customer-document-runtime
  caller: customer-agent-standalone
  keyId: customer-2026
  signingKeyRef: file:docx-local-signing.pk8.pem
```

部署方交给本地 `doc-toolkit` 的材料是同一 `kid` 的 RSA 公钥 JWKS、预期签发方和调用服务、部署租户与 App 编码。服务按进程选择 `OFFLINE` 信任，平台服务沿用 `PORTAL`。`signingKeyRef` 指向部署侧受限权限的独立 PKCS#8 RSA 私钥。部署侧负责配置及密钥目录权限，Bundle 签名材料单独管理。文档运行时跳过系统代理并拒绝重定向。安装先验证交付签名和 DOCX 合同，再校验部署配置、宿主保护与本地服务探活。

服务票据使用 RS256，JWS 头为 `typ=at+jwt`、`alg=RS256`、`kid`。载荷为以下字段。

| 字段 | 值 |
| --- | --- |
| `iss`, `caller`, `client_id` | 部署的签发方及调用服务。`caller` 与 `client_id` 相同 |
| `aud`, `target`, `token_use`, `authority_mode` | `urn:agent-platform:service:doc-toolkit`、`doc-toolkit`、`service`、`offline` |
| `tenant_id`, `sub` | 配置租户和已验证的宿主身份 |
| `scope`, `action` | 同一个固定动作 `doc-toolkit.docx.read`、`doc-toolkit.docx.write`、`doc-toolkit.receipt.read` 或 `doc-toolkit.file.read` |
| `resource` | `{kind:"standalone-app-release",id:<App 编码>,version_digest:<带 sha256: 前缀的 releaseId>}` |
| `document_invocation` | `request_id`、`created_at`、`skill_code`、`skill_version_id`、`contract_sha256`、`session_id`、`run_id`、`params_sha256`、`input_file_sha256` |
| `iat`, `nbf`, `exp`, `jti` | 签发秒数、同一生效秒数、不超过 60 秒的有效期及随机 ID |
| `file_id` | 仅下载动作携带，须与下载路径中的服务临时文件 ID 一致 |

`request_id` 使用 `docx_` 加 64 位小写十六进制，写入同时作为 `Idempotency-Key`。`created_at` 使用首次派发的固定 UTC 秒数。`contract_sha256` 采用带 `sha256:` 前缀的冻结来源摘要。`params_sha256` 对 multipart 中原始 UTF-8 `params` 字节计算裸十六进制 SHA-256，`input_file_sha256` 为原始文件字节摘要，无文件时传 JSON `null`。服务在解析文档前核对两项输入摘要。回执与取件使用相同的 `resource`、`document_invocation` 及原主体，保留在首次创建起 24 小时以内。回执和文件下载各用独立短期动作，重取只允许 GET。

## 宿主上传、下载和核对

- 通过受保护的宿主通道向 `POST /v1/apps/{appCode}/sessions/{sessionId}/artifacts` 发送原始 DOCX，`Content-Type` 取 DOCX MIME。返回本地 `artifactId`、字节数及 SHA-256。文件限额 16 MiB，按现有会话所有者和有效期隔离，使用对应会话的工具授权才能发送给已配置的文档服务。
- 工具输入使用 `artifactId` 或可选的 `templateArtifactId`，`params` 使用 UTF-8 JSON 字符串。宿主业务意图由受保护的工具授权提供。生成成功后，运行时核对服务文件长度、MIME 与摘要，再归档到原运行。宿主从 `GET /v1/runs/{runId}` 读取 `artifacts`，按 `downloadPath` 下载；两条路径都校验主体。归档与上传文件进入会话 SQLite 备份，并按会话失效条件限制访问。
- 审核人可用 `write-document-receipt --config runtime.yaml --id <approvalId>` 在受信任终端核对结果。CLI 验证现有审核人身份，复用原主体、发布与请求，执行只读回执查询。若服务已生成文件，验证取件后将同一不可变产物登记回原运行。`evidenceSha256` 供现有 `write-reconcile` 核对与签收。无记录仍为结果未知，审核签收前同一业务意图保持阻断。
