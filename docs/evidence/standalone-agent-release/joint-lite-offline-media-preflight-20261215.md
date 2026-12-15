# 台账 30 lite 离线介质预验

2026-12-15，在 D 盘本机 WSL 的 Linux x86_64 musl 环境复用 M5 的打包方式。`jlink` 生成 OpenJDK 21.0.13.1 运行库，`agent-runtime` 从解包目录启动自带 Java。已验证 RSA 服务票、Ed25519 Bundle 验签和 HTTP 入口使用同一随包运行库。

| 检查 | 回执 |
| --- | --- |
| 构建与核对 | 独立运行时、Bundle 和内核源码与 `08205833` 已验构建一致。介质共 68,003,879 字节，SHA-256 `2b68a43658d4c07a649a2c54d142a0f9bc6f43e96d53f10d5873b4c4c37efe6c`。解包逐项核对了 `MEDIA-SHA256SUMS` 的 75 个文件，Java 动态加载器为 `/lib/ld-musl-x86_64.so.1`。 |
| 部署材料检查 | 介质有 DOCX 操作说明及带部署引用的注释示例。两份生产 CLI JAR 未发现项目测试类、DOCX 样例及私钥文件。独立 DOCX 测试根、测试包、文档公钥集及签发私钥在解包目录之外另行交接。 |
| 旧正式归档 | 介质携带 M5 已验的正式 `um-assistant@3`，其 `releaseId` 为 `sha256:8c8f0e13c0c54529991260b6a4deeb29ff248fbcbd55b387ebef707de5e79e14`。在独立网络中用另行预置的公钥根安装，唯一默认模型连测、本机 HTTP 会话、计划确认和运行成功。异主体会话和运行查询返回 404。 |
| 新 DOCX 路径 | 同一个包内 CLI 外接独立签名 DOCX 测试发布。独立文档服务实测三个 POST、两个回执 GET、三个取件 GET。批准前及原意图重提无额外写 POST，跨主体下载 404。终端核对后未知写入为 0。两份实际输出分别为 36,795 和 36,624 字节，经 MIME、`.docx` 文件名、SHA-256 和正文核对。 |

介质预验及两个测试链均在仅回环的本机网络命名空间执行。构建和运行回执存于 `.local/b1/media30/`。本轮为正式 DOCX 试点交接和台账 30 联验准备候选，介质中的应用版本沿用旧正式回归包。 [DOCX 本机证据](b3-offline-docx-lite-20261215.md) · [M5 原介质证据](m5-offline-media-resources-20261215.md) · [介质操作说明](../../../deploy/standalone/OFFLINE-DELIVERY.md)
