# 智能体独立版离线介质

介质包含独立 CLI、归档验签工具、当前构建平台的 Java 21 运行库、签名 Bundle、可信清单、配置示例和 PG16 初始化脚本。macOS、Windows 或其他 Linux 发行版使用面向各自系统和架构生成的介质。发货方记录介质 SHA-256、收据中的发布标识及归档摘要。接收方通过部署方独立交接公钥及指纹建立发布信任。

## 安装

1. 在部署方的受控目录展开介质。通过独立交接摘要校验外层，随后用 `MEDIA-SHA256SUMS` 检查内含文件。linux 使用 `sha256sum -c MEDIA-SHA256SUMS`。
2. 保存 `runtime-lite.example.yaml` 或 `runtime-full.example.yaml` 为本机 `runtime.yaml`，填写租户、部署方独立预置信任根路径和持久目录。根据 Bundle 冻结能力登记本机工具和模型。模型和工具的实际密钥仅使用部署方的环境变量、凭据管理器或本机文件引用。多实例共享当前可信清单、专用 PG 和一致的诊断授权配置。
3. 运行 `agent-runtime trust-update --config runtime.yaml --trust-list delivery/release-trust.json --trust-signature delivery/release-trust.sig`。Windows 使用 `agent-runtime.cmd`。按回执赋值发布标识和归档摘要。
4. lite 使用 `agent-runtime install --config runtime.yaml --bundle delivery/bundle.tar.zst --release-id "$release_id" --archive-sha256 "$archive_sha256"`，再按 `models.example.yaml` 定稿部署模型。用 `agent-runtime model-apply --config runtime.yaml --settings models.yaml` 连测并保存，再运行 `agent-runtime start --config runtime.yaml`。
5. full 使用已准备的 PostgreSQL 16 单实例或部署方专用数据库。回环环境可执行 `init-full-postgres.sh` 创建新专库，远程 PG 使用 `verify-full` 和受信 CA。依次执行 `full prepare`、`full model-apply`、`full start`，各命令提供 `--bundle`、`--release-id` 和 `--archive-sha256`。模型保存动作同时传 `--settings models.yaml`。

签名 Bundle 声明 `tool.document.docx` 时，部署方先启动独立 `doc-toolkit` 服务，配好受保护宿主入口、文档服务地址和部署侧签发密钥引用，再执行 lite 安装。文档服务读取部署公钥，使用 `OFFLINE` 信任模式。安装后的上传、取件与结果核对按介质内说明操作。 [离线 DOCX 配置与文件边界](offline-docx.md)

业务调用来自受信宿主。宿主校验用户身份并覆盖转发头，按冻结技能和请求范围附带授权。任务计划批准后，副作用写入仍走独立的本机审批和结果核对。先用回环业务桩验收对话、任务、SSE 游标与租户隔离。

## 信任、诊断与恢复

密钥轮换通过重新验签的最新可信清单完成。更新后用旧包和新包分别核对签发键的状态，验证已吊销签发键及更低版本清单被拒。换回上一发布时始终使用当前信任。

需要诊断时先从已完成的运行选出报告，以 redacted 档导出。保留正文的档位使用已部署的策略和显式确认。诊断包与平台交换后，用结论签名公钥验证并归档。full 的诊断命令携带原签名归档和两份摘要。

lite 优先执行在线备份。升级前排空，结果未知进入核对，失败后读取维护状态并按候选回执恢复上一可信 Bundle 和一致性快照。full 先停止宿主新请求并核对未决运行及写入，保留原库，从可信回执恢复到另一空专库。候选自检失败时原发布和原库仍可使用。预验后才允许宿主转发，已经放量时需先核对新增写入及回退范围。

full PostgreSQL 原生工具由目标环境的离线软件源或部署方提供，与数据库同为 16 主版本。
