# 台账 28、30 的正式 lite DOCX 介质联验

2026-12-15，使用 `f025f4faea0d8e3554a3ec24cb34b9be6cd39eed` 的干净 Git 源码，在本机 D 盘 WSL 的 Linux x86_64 musl 环境构建两份 CLI 和 OpenJDK 21.0.13.1 随包运行库。Java 定向 reactor 复跑 33 项全过，其中 Bundle 两项、独立运行时 31 项，失败、异常和跳过均为零。生产 `doc-toolkit` 源码同一提交，使用锁定 Python OCI 基础并以普通用户在仅有回环的网络命名空间运行。为复现响应丢失及计划顺序，本机验证使用确定性模型。正式平台模型评测另有实际 DeepSeek 回执。

| 交付标识 | 实测值 |
| --- | --- |
| 正式 App 发布 | `builtin_docx_chat_pilot@1` |
| `releaseId` | `sha256:510fd7f167b02792b0f56002d5fb64907fea36ec52e2df6d75168895a9697792` |
| `contentDigest` | `sha256:03f80f776abb5ea0b5d5673699e668d4baee7d6186b8b9303b753cee60b8b267` |
| Bundle 归档 SHA-256 | `sha256:8ba9fb74f8051f4728b96f98dd36589adcc11c208918ba779f3e3db36f8d1e3e` |
| Linux x86_64 musl 介质 | `builtin-docx-chat-pilot-v1-lite-linux-x86_64-musl-f025f4fa.tar.gz`，68,003,355 字节 |
| 介质 SHA-256 | `f98729ee668466f525402a53c61796d03198fa5cffba04e20e3e5def0d692ad0` |

从正式门户下载件原样装配介质。随包 Java 验原签名，发行信任版本为 1，解包后的 75 项 `MEDIA-SHA256SUMS` 全部通过。运行端用独立预置公钥和原 Bundle 安装。文档票据公钥属于本地服务部署，签发私钥只在运行端受控目录。默认配置保留部署引用和注释。

| 验收场景 | 实际结果 |
| --- | --- |
| 签名冻结与启动条件 | `doc_docx_read` 的来源行 ID `15`，契约 SHA-256 `b50f9dc07c54119a7ad6b3a253198ccac5cf62fbcdb9610187809b8a9331ba6b`。`doc_docx_write` 的来源行 ID `16`，契约 SHA-256 `3bc8168d3deb02251bb24a22677c5565bc0aefd6fed63e352b062f1957564e5f`，独立确认角色 `APPROVER`。冷装缺服务配置或宿主保护均拒绝。保存与连测后只有一个默认模型。 |
| 宿主、上传与读取 | 本机受保护宿主按签名守卫核对 `bizSystemCode`，有 `bizSystemCode=agent-platform` 的主体可在本会话上传并读取金样 DOCX。缺属性的主体计划中没有文档工具，服务调用增量为零。同样具备属性的另一主体引用首个主体的文件时失败，转发增量为零。 |
| 正常写入与下载 | 计划确认与本地副作用确认分开。经新意图审批后，正常无模板生成 36,624 字节 DOCX，SHA-256 `eaea5b61597e98eb0aa513347d6a6fc254040ca3d6aab0e1620afcb0b12a31dd`，正文写入“独立部署正常写”。下载核对 SHA-256、MIME 和 `.docx`。 |
| 未知写入与只读恢复 | 模板写批准前零写 POST。文档服务实际生成并落账后，故障夹具替换成功响应，运行进入 `WRITE_OUTCOME_UNKNOWN`。同一意图重提不派发。审核人两次执行 `write-document-receipt`，原回执 GET 和文件 GET 各两次，归档同一份 36,795 字节 DOCX，SHA-256 `62981fd47036c937ebab7ec246e17c5226f3966c352e10fe34993e304d809487`，正文命中“南区一号机”。另一主体下载 404。审核人签收 `APPLIED`，同意图重提再核实零服务请求，未知写归零。 |
| 旧正式版对照 | 同一包内 CLI 在独立状态目录导入 `um-assistant@3` 的原根和原归档，模型连测、会话、人工计划确认和执行成功。另一主体的会话和运行查询均返回 404。两个正式发布各自沿用原信任域。 |
| 本机退回 | 同一随包 Java 和 CLI 使用专用同应用签名发布演练。排空超时后旧会话仍可读取。失败自检保留原发布及其可用状态。成功升级保留既有运行的原发布绑定。使用当前信任版本 2 成功退回原发布和配对会话快照。 |

回执保存在 `.local/b1/media30/`，包括 `formal-docx-embedded-launcher.log`、`formal-candidate-old-release-regression.log`、`formal-candidate-local-rollback.log` 和 `f025f4fa-clean-runtime.log`。交付介质保存在同目录。正式 DOCX 链的实际服务调用合计三个 POST、两个回执 GET、三个取件 GET。测试状态、故障夹具和部署私钥存放在独立本机目录。E2 保持冻结。[lite 预验](joint-lite-offline-media-preflight-20261215.md) · [离线安装说明](../../../deploy/standalone/OFFLINE-DELIVERY.md)
