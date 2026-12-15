# DOCX 平台本机接线与验收记录

2026-12-15 在 `feature/offline-agent-release-upgrade` 的同一工作树验证。候选含连接配置入口 `9c8a0272`、独立 DOCX 服务 `76a72565` 及本次 Java 接线。使用 WSL 独立网络命名空间，仅起 loopback，无 IPv4 或 IPv6 默认路由。正式 Authority、Gateway、Skill、App、Engine、PostgreSQL 16、Redis、MinIO 均运行于本机，DOCX 服务运行于锁定的 Python 3.12 OCI 根目录。E2 未参与。

## 已实测

| 路径 | 实测结果 |
| --- | --- |
| 平台分模块编译和打包 | `mvn -o -B -ntp -pl authority-service,skill-registry,engine-runtime,platform-gateway,app-management -am -DskipTests package` 成功。 |
| 票据与技能适配定向测试 | 公共调用绑定 2 通过，正式 Authority 5 通过，Skill 76 通过。累计 83 通过、0 失败、0 跳过。覆盖角色绑定、原 `app-version`、换资源拒绝、查询票不能签发写票、双操作连接筛选及 DOCX/ZIP 扩展名。 |
| 正式门户产物落库和读回 | 上传、原主体下载均 200。DOCX 文件 35,617 字节，精确 MIME 和 `.docx`，SHA-256 `d44d6d41abdc2f2eeae2a5ee5dc98d2fa16b8021dc299184e3e5484eac7c7e71`。同租户其他主体下载返回 404 `ARTIFACT_NOT_FOUND`。 |
| 正式 Authority 与文档服务联通 | 使用实际发布试点 `docx_pilot_1517d2@1` 及 `0a6479d7ab27cd928204f6829a3becd1937a35825b30decfd773acd695f4e518` 作签名资源，测试夹具通过正式服务交换签发 DOCX 票。读取金样 5 段完全一致，损坏输入 400 `DOCUMENT_INVALID`。 |
| 两种写入模式与只读回执 | 无模板和有模板各生成一份 DOCX。重复同一调用均返回原回执，独立只读票查询均 200，签名取件均 200，另一主体取件均 404。两份文件分别为 36,597、36,795 字节，核对内容、MIME、扩展名、长度和 SHA-256。 |
| 正常建连接与草稿 | 正式门户已创建并批准 `doc-toolkit@1` 连接档案、环境绑定和精确读写操作授权。另两主体写连接配置均 403。正常创建读、写 DRAFT，分别为 `skillVersionId=15`、`16`。 |

两种写入以精确冻结技能的协议夹具取证。文档服务实际验了 Authority 发出的签名票和业务字节。平台上传下载和文档协议分别取证，尚待用同一次 Engine 真实调用串接两段。

## 尚待验收

- 普通门户 `connection-test` 读、写均返回 `403 SYS-AUTH-403`。Authority 已签发 `gateway → skill → engine` 的 `skill.draft-test.start` 票，Engine 的构建资源绑定拦截转入内部受控入口，DOCX 服务在这两项请求期间收到 0 次请求。恢复条件是正式 Engine 入场能仅接收已获准的精确草稿受控测试，并沿用该调用的独立写确认。
- 正式计划的受保护运行尚需处理 Skill 返回的 `WAITING_APPROVAL`，登记并等待对原 `callId`、技能版本、参数摘要的独立批准，然后按租约恢复。现有计划批准的回执不具备这项发布验收所要求的写批准事实。待补正式权限、审批、防重和恢复实测后签收 22。

可复查日志位于当前 worktree 的 `.local/b1/platform-docx/`。其中 `build-final.log` 为候选打包，`targeted-commit.log` 记录最终定向测试。历史 `targeted-final.log` 有一项把服务票有效期误与短期决策有效期比较的断言失败。历史 `targeted-approved-connection.log` 在缺少测试环境租户凭据映射时有 6 项失败，补齐测试夹具后复跑全绿。`probe-docx-wire.log` 和 `probe-draft.log` 包含协议和草稿回执。连接配置和实际 APP 发布回执位于 `.local/b1/drafts-api-connected.log` 与 `.local/b1/docx-pilot-evaluate.log`。
