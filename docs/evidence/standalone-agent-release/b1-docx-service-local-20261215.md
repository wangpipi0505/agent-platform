# 台账 22 DOCX 服务本机技术回执

2026-12-15，`feature/offline-agent-release-upgrade` 候选基线 `75c25369`，叠加文档服务及其专用测试。服务侧验证包含读取、生成、回执和取件。平台主链的正式 IAM、上传、原调用归档和两个下载入口由 22 的平台联调回执核对。 [服务部署与票据配置](../../../deploy/doc-toolkit/README.md)

## 环境与结果

| 验证 | 环境 | 结果 |
| --- | --- | --- |
| Python 锁包与依赖检查 | Windows amd64 CPython 3.14.5，本机专用 venv | 16 项按哈希安装，`pip check` 通过 |
| 目标 Linux 锁包与依赖检查 | 本机 WSL 专用分发，复原官方 OCI Linux amd64 根目录，CPython 3.12.16。16 个 wheel 以 `--no-index --require-hashes` 安装 | `pip check` 通过。运行测试的 UID/GID 为 65532 |
| 契约、DOCX 金样与 HTTP | 本机 Windows 和上述 Linux | 各 17 项通过，0 失败、0 异常、0 跳过。其中 8 项使用真实回环 HTTP 和短期 RS256 签名票据 |
| Windows 服务入口 | 本机 Windows 进程，单独的临时持久化目录和回环端口。启动 `python -m doc_toolkit` | `DOC_TOOLKIT_CLI_LOCAL_PASS`。读取 5 个块，生成 35,617 字节，实测 POST 0.315 秒。出件 MIME 与独立下载检测一致，SHA-256 为 `535f458ed293e57585134ea3fff08f88d77f3812e58cfb1ae8a446b8cda00fd1`，第二主体返回 404 |
| Linux 服务入口 | 本机 WSL 的独立网络命名空间，仅启用回环。启动 `python -m doc_toolkit`，调用探活、读取、生成、回执、文件下载和第二主体拒绝 | `DOC_TOOLKIT_CLI_LOCAL_PASS`，探活 `ready`，读取 5 个块。生成 36,921 字节，实测 POST 0.542 秒，SHA-256 为 `36a03666de14eb1ae75197c503a3f38db5c7548af6e948f3178c191c20158339`。下载摘要相同，MIME 为 DOCX，第二主体返回 404 |
| 配置及协议 | 本机 Docker Compose 配置校验，OpenAPI 3.1 校验器 0.9.0 | 验证和试点两个 Compose profile 配置通过，OpenAPI 校验通过。Docker daemon 未启用，服务入口使用上述本机 Linux 根目录验证 |

Linux 根目录使用官方镜像平台清单 `sha256:4a68d3169325c47e1bafbb86425220f03fbdff6f079a419e8d39407183288217`。首次解包校验发现手工 chroot 缺容器通常提供的 `/dev/null`，补齐该设备后完整复跑。HTTP 测试在监听线程内收口套接字，消除 Windows 提前关闭 select 的竞态。Windows 单独启动检查的早期运行曾在工作区的暂存目录下超时，使用专用临时存储目录复跑成功。 [固定依赖及镜像](../../../deploy/doc-toolkit/README.md#本机验证)

## 已验证回路

- DOCX 按文档顺序返回标题、段落及表格。游标只允许用于相同主体、App 版本、文件摘要和读取条件。两种写入都成功，无模板生成 A4，带模板保留跨 run 占位的样式。
- 确认相同作用域、相同指纹的并发请求最终只认同一产物。使用相同请求键提交不同参数返回 409。服务重启后，同一只读回执仍可获取。
- 生成的响应体未被调用方读取时，只发回执 GET 和文件 GET 恢复产物。持久化记录只有一条 `SUCCEEDED`。仅落账而中断的请求重启后仍为 `PROCESSING`，重提为 409。
- 使用真实运行子进程压缩时限，服务返回 504。子进程被终止且产物尚未发布后，回执证明 `NOT_APPLIED`，同键重提拒绝。
- 无票、错受众、错签发者或票据过期返回 401。错动作、无签名文档调用绑定或回执路径不匹配返回 403。同一租户的第二主体、另一租户和不同请求键领取同一文件时返回 404。超过文件上限返回 413。

## 复跑

在仓库根目录的固定依赖环境执行。回环 HTTP 用例的签名材料由测试即时生成，服务实际部署要求登记环境 Authority 的公开验签材料及调用方，代码和配置没有静态测试凭据。

```text
python -m pip --isolated install --only-binary=:all: --require-hashes -r deploy/doc-toolkit/requirements.lock
python -m pip check
python -m unittest discover -s deploy/doc-toolkit/tests -v
python -m openapi_spec_validator contracts/document-toolkit/openapi.json
docker --host npipe:////./pipe/docker_engine compose -f deploy/doc-toolkit/compose.yaml --profile verification --profile pilot config --quiet
```

服务的票据检验以 `app-version` 和门户原授权为边界，使用 Authority 签发的 `document_invocation` 绑定本次请求的精确技能版本、原受理时刻和契约摘要。平台通过批准连接的四个独立动作发票。文件和回执在服务可见期内由同一存储事务关联；主平台生产数据和归档仍以现有平台主链为准。
