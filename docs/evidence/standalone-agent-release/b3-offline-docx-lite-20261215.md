# 台账 28 的 lite DOCX 签名试验

2026-12-15 在本机 D 盘专用 WSL 网络命名空间复跑。命名空间仅启用回环，IPv4 和 IPv6 路由表均为空。运行端是打包的 Java CLI 和实际 SQLite 会话数据库，文档端是锁定的 Python 3.12 OCI 基础和仓库的 `doc-toolkit` 服务，以非 root 用户运行并开启 `OFFLINE` 验签。使用确定性本机模型夹具安排工具调用和故障时序。测试包单独以 Ed25519 签发，文档服务只持有部署侧 RSA 公钥，私钥和已验身份凭据留在独立本机目录。

| 场景 | 实际结果 |
| --- | --- |
| 冻结与安装 | 签名测试包 `releaseId=sha256:d3059c51dd88ea1404ac03403c6662dfdcfc9b83abf6ef472c925a0a18befffd`，归档 SHA-256 `sha256:ba331b79765828a53c431d249222a70b19db493b5658e31de083a3cb6c71aec9`。冻结两项 DOCX 的精确来源、multipart 和相对路径。缺部署服务配置和宿主保护均拒绝激活。 |
| 上传与真实读取 | 所有者经运行时会话上传 `source.docx` 和 `template.docx`。`doc_docx_read` 返回金样“设备巡检记录”。大小写不同的第二身份尝试在原会话上传返回 404，在自己的会话使用首个身份的文件 ID 启动后失败，文档服务的 POST 计数无变化。 |
| 有模板写入与响应丢失 | 本机确认签收前下游写 POST 为零。批准后服务执行并提交模板结果，故障夹具替换该次成功响应。运行时保留 `WRITE_OUTCOME_UNKNOWN`。使用同一意图重提没有增加 POST。 |
| 恢复与最终核对 | 受权审核人在终端两次调用 `write-document-receipt`，两个 GET 查询回执与两个 GET 取件均复用原请求，归档同一份 36,795 字节 DOCX。文件 SHA-256 `368786e206611edbf2350624549933c4adad402263c235c65fa36444e1a433d7`，正文命中“南区一号机”。第二身份下载返回 404。审核人用证据摘要签收 `APPLIED` 后，未知写归零，再次重提原业务意图没有增加任何服务请求。 |
| 无模板写入 | 新意图另行审批和正常派发。同一运行的成品 36,624 字节，SHA-256 `54cf81637e68ebb8b7753eddcb0adb2706021b3f8f75a55ce1ae3397c138f896`，DOCX 正文命中“独立部署正常写”。 |
| 回归 | 本机 JDK 21 的 Maven reactor `verify` 通过。Bundle 2 项，独立运行时 23 项，通过 25 项，失败、异常、跳过为零。其中 `LocalDocumentAssetsTest` 校验所有者、会话、运行及发布边界、重复归档、MIME 和 `.docx` 文件名，并从 SQLite 在线备份重读归档。 |

完整运行的文档调用为三个 POST（一读、两个经审批的写）、两个回执 GET、三个取件 GET。终端审核与故障夹具均在本机专用测试部署执行。回执位于 `.local/b1/offline-docx-http-proof.log` 和 `.local/b1/offline-docx-linux-verify.log`。

本证据使用独立签名测试发布，覆盖 lite DOCX。正式平台已发布试点的 IAM 导出、内置集升版和停用、回放、插件治理及联合签收由台账 28 汇总。[离线 DOCX 配置和核对入口](../../../contracts/agent-runtime/offline-docx.md)
