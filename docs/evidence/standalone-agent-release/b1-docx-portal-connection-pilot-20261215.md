# DOCX 正式门户连接和试点发布回执

2026-12-15。本机第二个隔离候选无外网路由，使用真实 Authority、Gateway、App、Engine、Skill、MinIO 和 PostgreSQL 16.16。所有主体、凭据、连接和 App 都是此轮专库的测试数据。评测期间同源监测服务临时启动，结束后已关闭。

| 用例 | 实际结果 |
| --- | --- |
| 连接管理入口 | 修复前登录测试主体在普通 `POST /admin/connection-profiles` 得到 403。`9c8a0272` 修订后，正式 IAM 的当前租户 ADMIN 通过门户创建并批准 `doc-toolkit@1` 连接档案、授予精确 `doc_docx_read` 与 `doc_docx_write` 使用权、配置并批准同名环境绑定。读回的档案和绑定都是 APPROVED。两名无管理员授权的同租户账号写连接分别返回 403 `PLATFORM_CAPABILITY_DENIED`。 |
| 真实技能草稿与输入 | 经普通 `POST /admin/skills` 创建 `doc_docx_read` DRAFT 版本 ID 15、`doc_docx_write` DRAFT 版本 ID 16。真实门户上传已有金样并取得所有者绑定的本机产物 ID。场景使用批准连接和固定回执路径。 |
| 正式运行入口授权根 | 通过普通门户创建试点 `docx_pilot_1517d2` FLOW 草稿，评测记录 `er_ba7ff822-e7ef-48f2-990c-b9ae4d2ff694` 为 ACCEPTED，预检通过，正式发布版本 1。精确候选 SHA-256 `0a6479d7ab27cd928204f6829a3becd1937a35825b30decfd773acd695f4e518`。该试点作为后续受控测试的真实应用授权根，图只返回固定回环输入。 |
| 普通技能发布的剩余门槛 | DOCX 读、写两份 DRAFT 的标准 connection-test 请求均实际返回 403，doc-toolkit 没有收到请求。Gateway→Skill→Engine 已签发标准委派，Engine 暂不接受该门户父资源用于受控草稿运行。技能版本仍是 DRAFT。须在实际身份、精确版本及写确认下打通测试后才能完成普通发布。 |

本机原始回执 `.local/b1/drafts-api-connected.log`、`.local/b1/docx-pilot-evaluate.log`。首次授予操作返回 400，原因是夹具对已有幂等授权载荷额外加入 `requestId`。移除该夹具字段后完成两条授权。首次试点评测因新候选缺少 Monitor 得到 502，补起真实服务后完整通过。连接入口 `PlatformBuildRoutesTest` 8 项全部通过，Maven reactor 成功，见 `.local/b1/connection-governance.log`。

本轮未访问或更改 E2。
