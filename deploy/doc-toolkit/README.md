# doc-toolkit 文档服务

独立内网 HTTP 服务提供 DOCX 读写、XLSX 读写、PDF 正文抽取和 PPTX 读取。Linux amd64 部署使用固定 Python 3.12.16 镜像和十六项带 SHA-256 的直接／传递依赖。验证包含线协议、金样和回环 HTTP。 [线协议](../../contracts/document-toolkit/openapi.json) · [第三方许可](../../docs/licenses/doc-toolkit.md)

## 本机验证

从仓库根目录运行。Windows 使用 Python 3.14 amd64，目标 Linux 使用 Python 3.12 amd64。

```powershell
python -m venv .local/document-toolkit/verify
$docToolkitPython = '.local/document-toolkit/verify/Scripts/python.exe'
& $docToolkitPython -m pip --isolated install --only-binary=:all: --require-hashes -r deploy/doc-toolkit/requirements.lock
& $docToolkitPython -m pip check
& $docToolkitPython -m unittest discover -s deploy/doc-toolkit/tests -v
docker --host npipe:////./pipe/docker_engine compose -f deploy/doc-toolkit/compose.yaml --profile verification --profile pilot config --quiet
docker --host npipe:////./pipe/docker_engine compose -f deploy/doc-toolkit/compose.yaml --profile verification run --rm --build golden
```

HTTP 用例使用每次启动时生成的合成 RSA 测试私钥和仅进程内可见的公开 JWKS。验证数据由项目自拟，期望结果保存在 [金样断言](../../contracts/document-toolkit/fixtures/docx-golden.json) 中。

## 正式 IAM 连接

| 配置 | 值 |
| --- | --- |
| `DOC_TOOLKIT_ISSUER` | 本环境 Authority 的确切签发者 |
| `DOC_TOOLKIT_ALLOWED_CALLER` | 已登记的 skill-registry Authority 客户端 ID |
| `DOC_TOOLKIT_JWKS_FILE` | 运维提供的本地只读公钥集文件路径。允许多把按 `kid` 区分的 RSA 验签键 |
| `DOC_TOOLKIT_STATE_DIR` | 单独的持久化目录，负责临时回执及文件，需服务运行主体可写 |
| `DOC_TOOLKIT_BIND`、`DOC_TOOLKIT_PORT` | 直接运行默认 `127.0.0.1:18087`。镜像内为 `0.0.0.0:8080`，本机 Compose 映射回环端口 |
| `DOC_TOOLKIT_LIMITS_FILE` | 默认使用仓库 [试点限额](../../contracts/document-toolkit/limits.json) |
| `DOC_TOOLKIT_AUTHORITY_MODE` | 默认 `PORTAL`。独立 DOCX 试点服务设置 `OFFLINE` |

启动前将可信公钥集、签发者及调用方登记好。PowerShell 本机候选设置上述变量后启动进程。

```powershell
$env:PYTHONPATH = (Resolve-Path deploy/doc-toolkit).Path
& '.local/document-toolkit/verify/Scripts/python.exe' -m doc_toolkit
```

使用本机 Docker 时，还需设置 `DOC_TOOLKIT_JWKS_PATH` 指向宿主只读公钥集，并用 `pilot` profile 启动。容器以 UID/GID 65532 运行，使用独立持久化卷和只读根文件系统。 `DOC_TOOLKIT_LOCAL_PORT` 可选，默认 18087。

```powershell
docker --host npipe:////./pipe/docker_engine compose -f deploy/doc-toolkit/compose.yaml --profile pilot up --build doc-toolkit
```

服务检查 `typ=at+jwt`、RS256、固定 `iss`、`aud=urn:agent-platform:service:doc-toolkit`、`target=doc-toolkit`、`token_use=service`、`authority_mode=delegated`、调用方和有效期。主体来自签名的 `tenant_id/sub`，原批准资源为 `app-version`，与 `operation.resource` 完全相同且 `operation.origin_kind=PORTAL`。签名的 `document_invocation` 含 `request_id`、原受理时刻 `created_at`、`skill_code`、正整数 `skill_version_id` 和 `contract_sha256=sha256:+64 位小写十六进制`。DOCX 请求 ID 为 `docx_` 加 64 位小写十六进制，其余操作为 `doc_` 加同格式摘要。票据有效期最多 120 秒并受委派及操作有效期限制。平台负责为每个服务动作重新取得当前授权。

独立 DOCX 使用单独服务进程、数据卷和部署公钥集。设置 `DOC_TOOLKIT_AUTHORITY_MODE=OFFLINE`、`DOC_TOOLKIT_OFFLINE_TENANT` 和 `DOC_TOOLKIT_OFFLINE_APP`，签发者与调用方和 `runtime.yaml` 完全匹配。用 Compose 时为独立部署指定单独项目名和回环端口。每次调用校验签名的 Bundle 发布标识、会话与运行、原始参数及文件摘要。写入回执和下载分别使用 GET 专用票据，试点仅开放两项 DOCX 固定动作及关联查证。 [独立 DOCX 配置](../../contracts/agent-runtime/offline-docx.md)

| 动作与路径 | 精确约束 |
| --- | --- |
| `doc-toolkit.docx.read`，`POST /v1/docx/read` | `doc_docx_read`。表单必须有 `params` 和一个 DOCX `file`。游标绑定同主体、原 App 版本、输入文件摘要和页大小 |
| `doc-toolkit.docx.write`，`POST /v1/docx/write` | `doc_docx_write`。 `Idempotency-Key` 等于签名请求 ID。无模板时提供 `blocks`，带模板时提供 `replacements` 和 DOCX `file` |
| `doc-toolkit.xlsx.read`，`POST /v1/xlsx/read` | `doc_xlsx_read`。固定工作表名称和单元格范围，返回带类型的值及公式文本 |
| `doc-toolkit.xlsx.write`，`POST /v1/xlsx/write` | `doc_xlsx_write`。输入为有界的工作表及有类型的单元格，允许省略模板。`Idempotency-Key` 等于签名请求 ID |
| `doc-toolkit.pdf.extract`，`POST /v1/pdf/extract` | `doc_pdf_extract`。按指定页码提取嵌入正文，扫描页按空正文返回，启用有界 PDF 解码 |
| `doc-toolkit.pptx.read`，`POST /v1/pptx/read` | `doc_pptx_read`。投影幻灯片顺序、文本及表格，按页继续读取 |
| `doc-toolkit.docx.preview`，`POST /v1/docx/preview` | 仅精确 DOCX 草稿预检。专用票绑定经过核验的门户编辑主体、草稿版本和合同摘要。无需写入幂等键，临时解析或试渲染后返回验证元数据 |
| `doc-toolkit.preview`，`POST /v1/preview` | 绑定 XLSX 两项、PDF 或 PPTX 的一个精确草稿。返回同形预检证据，`operation` 按签名技能取 `read`、`write` 或 `extract` |
| `doc-toolkit.receipt.read`，`GET /v1/receipts/{requestId}` | DOCX 与 XLSX 写入。路径 ID 等于签名请求 ID，回执与原应用版本、租户、主体、操作及调用绑定 |
| `doc-toolkit.file.read`，`GET /v1/files/{outputFileId}/download` | DOCX 与 XLSX 写入。仅下载同一原请求成功回执中的产物，按签名写入操作返回匹配 MIME、长度及扩展名 |

草稿固定 App 已批准的 `doc-toolkit` 档案和环境绑定。经受控导入且自带精确连接回执的草稿沿用同一绑定。存量草稿预检可使用部署方的 `agent.document-toolkit.preview.environment`、`agent.document-toolkit.preview.profile-rev` 与 `agent.document-toolkit.preview.binding-rev`，发布时需固定实际采用的连接修订。Skill 每次核对当前连接授权后申请以 `platform-build` 为根并带签名 `document_preview` 的独立票。两条预检路径分别校验其格式，普通写入、回执查询和取件拒绝预检票。试渲染只使用私有临时目录，结束即删除。

## 写入恢复与维护

服务先持久化 `PROCESSING`，在单独子进程执行有界解析或生成，最后以一个事务存入文件字节和成功回执。只有确认子进程退出且文件还在私有暂存阶段，才允许登记 `NOT_APPLIED`。请求响应丢失时，凭同一签名绑定查回执，再按返回的文件 ID 取件。原请求重提仅返回同一结果或当前状态。进程中断且无法确定结果时，回执保留 `PROCESSING` 供核对。日志包含已授权动作、请求 ID、持有者摘要、HTTP 状态及固定错误码。

产物和回执从可信 `created_at` 起可见 24 小时。经运维核对后，可在同一配置下运行 `python -m doc_toolkit --prune-expired-files` 回收已过期文件的逻辑容量。原幂等记录仍保留用于拒绝重放。验签公钥更新后重启进程加载新公钥集，并按同一签发者保留持久化卷。平台已有的产物留存和下载权限继续由平台管理。

DOCX 正文按标题、段落和表格顺序读取。出件模板限定为可静态确认的正文段落和表格占位，含宏、活动对象、外部引用、文档域或无法确认替换位置的文件拒绝处理。
