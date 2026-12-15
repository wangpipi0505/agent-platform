# 内置 DOCX 本机正式导出与独立验包

2026-12-15 以本机正式 IAM 复用 `builtin_docx_chat_pilot@1`，发布行 3。应用候选 `fa2233e8107955488085f47175e0752d33a0c0d2a56c522b7ccbf78ccfc6c15a`，原正式评测 `er_e5d6e9ed-988d-46b2-86f0-3114712b1218` 为 `ACCEPTED`。申请导出和下载沿用版本管理接口及固定候选查询参数。 [正式发布及实际模型回执](b3-builtin-chat-formal-20261215.md)

| 核对项 | 实测 |
| --- | --- |
| 归档标识 | `releaseId` 为 `sha256:510fd7f167b02792b0f56002d5fb64907fea36ec52e2df6d75168895a9697792`。 |
| 归档 SHA-256 | `sha256:8ba9fb74f8051f4728b96f98dd36589adcc11c208918ba779f3e3db36f8d1e3e`，正式收据、`SHA256SUMS` 与下载文件实际摘要一致。 |
| 内容 SHA-256 | `sha256:03f80f776abb5ea0b5d5673699e668d4baee7d6186b8b9303b753cee60b8b267`。独立验包使用预装的本机试点根与信任清单版本 1。 |
| IAM | 有权身份导出成功，归档 4,035 字节、可信清单 393 字节、分离签名 64 字节、校验表 81 字节均下载 200。另一同租户身份导出及逐项下载均为 403。 |
| 冻结合同 | `doc_docx_read@1` 记录 15，源 SHA-256 `b50f9dc07c54119a7ad6b3a253198ccac5cf62fbcdb9610187809b8a9331ba6b`。`doc_docx_write@1` 记录 16，源 SHA-256 `3bc8168d3deb02251bb24a22677c5565bc0aefd6fed63e352b062f1957564e5f`。签名归档恰好保留这两项冻结技能与 `confirm` 计划模式，技能端点使用部署引用 `tools.<code>`，鉴权为 `DOC_TOOLKIT_OFFLINE`。 |
| 错档拒绝 | 同一签名包置于 full 验签路径返回 `BUNDLE_CAPABILITY_UNSUPPORTED`。两项 DOCX 仍使用本轮明确的 lite 部署范围。 |

首次正式导出返回 `BUNDLE_SKILL_UNSUPPORTED`。只读技能的正式登记器将未使用的写返回契约与回执契约规范化为空对象。修复 `f025f4faea0d8e3554a3ec24cb34b9be6cd39eed` 接受这一正式形态，离线投影仍剔除这两段，任何非空写入契约仍会被拒绝。加载正式登记形态的回归、便携文档及内置集定向测试共 23 项全部通过。仅重启本机业务候选的 App 进程。重新导出时沿用原发布版本、候选摘要和 ACCEPTED 评测。

复查用 `.local/b1/recheck-builtin-docx-official.py` 读取原收据并逐项验证 IAM 与字节，用同提交 Bundle 依赖执行 `.local/b1/VerifyFormalDocxBundle.java`。本机公开交接材料可在 `.local/b1/media30/official-builtin-docx-510fd7f167b0/` 查阅。预装公钥与签名材料在接收部署时需通过受信交接核对。 [升版与原 App 回放](b3-builtin-version-upgrade-20261215.md)
