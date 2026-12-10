# V-07 用户管理系统嵌入验收

2026-12-10，本地租户 `local-v12`，应用 `um-assistant` v3。Chrome 访问环回 18071，UM 后端 18070，AP 网关 18080，SDK 15174。模型采用本地确定性夹具，技能调用真实 UM。未验证外部模型或正式 IAM 管理面签发。

## D05 身份与体验

- UM 后端仅用当前登录主体、固定应用和受限声明换票。普通账号无入口，伪造管理员字段和业务 API Key 两次请求分别返回 403。实际管理员经 AP 签发的主体为 `user-mgmt:1`，角色 `UM_ADMIN`，区域 `LOCAL`。每次请求按需取票，响应 no-store，短票有效期 300 秒，期间可复用。长期接入密钥仅在服务端。
- 经授权，在仅监听环回的 UM 测试环境通过配置接口临时关闭图形验证码，用正常登录页和账号密码登录。每批登录后在 finally 恢复原值 true，并核对配置和 captchaImage。最终两账号均在 UM 日志留下 Logout，补图会话单独注销返回 200，浏览器关闭。AP 会话保留供审计。
- [早期只读](initial-read.json) 查到 1 条，当时尚无可用体验，返回 409。随后发布本地体验 um-local-widget-v3，追加两张测试单。[最终请求](live.json) 中体验及输入声明均为 200。下图为实际 UM 页面，[组件隔离截图](component-only.png) 单独使用模拟响应。

![UM 内嵌助手](full-page.png)

## D06 至 D08 同一会话三轮

|操作|工具调用|结果|输入 / 输出|证据|
|---|---:|---|---:|---|
|查询待审批数|172|3|20 / 17|[查询](um-assistant.png)|
|批准 127，intent 为 v07-embed-127|173|状态 1，操作日志 309|20 / 63|[待确认](pending-127.png) · [结果](result-127.png)|
|驳回 128，intent 为 v07-embed-128|175|状态 2，理由材料不齐，操作日志 310|20 / 65|[待确认](pending-128.png) · [结果](result-128.png) · [恢复后底部](restored-128.png)|

发起人无权代为确认，助手显示等待提示。独立平台审批人核对 [127 快照](../approval-127.json) 和 [128 快照](../approval-128.json) 后分别通过管理 API 确认。两次执行均经历等待、确认、终态成功。页面保留“尚无可核验的业务回执”提示，因这组技能没有独立语义回执。以 [真实调用、UM 状态和审计回读](../embed-readback.json) 认定业务结果。验后停用批准产生的测试账号，见上级清理记录。

[历史恢复](restore.json) 使用所属账号按原 sessionId 再次打开，浏览器限制 /v1 仅 GET 和 OPTIONS，没有重复写入。三轮共输入 60、输出 145，恢复后按 run 去重。窗口取冻结模型 32000，按 U17 口径四舍五入为 0%。速率按输出除以运行墙钟时间，含审批等待。回读文件中的毫秒数仅累计模型调用时间。

复验时用新建的两张专用测试单和各自唯一的 ASCII intent。先查询，再分别输入批准或拒绝、单号、理由。等待独立审批，核对日志及账号状态，最后停用测试账号。不要重放本表业务写操作。

## 本地凭据边界和恢复

dev-hmac 环境调用管理签发接口返回 403 AUTHORITY_CONTEXT_MISSING。沿用 S7 本地夹具，在隔离库 agent_platform_u01_e2e 新增独立接入档案，未改现有档案或 IAM 校验。用 harness.mjs 的 vaultPut 保存随机密钥，只在档案保存引用和摘要。限制主体 1、UM_ADMIN、LOCAL，来源仅 http://127.0.0.1:18071 和 http://localhost:18071，无额外角色映射。仍经真实 /embed/ticket 校验来源、声明和签名。正式环境须由 IAM 授权管理面签发并复测。

本机保留联调档案。重启时由原 Windows 用户在进程内解开 AP 忽略目录 .local/v07-embed-key.dpapi，注入 UM_ASSISTANT_API_KEY 后启动 UM，绑定 127.0.0.1，禁止打印密钥。原包备份 .local/v07-um-backup.jar。部署变量见 UM README。

撤场时仅在上述隔离库事务内核对以下更新恰好命中一行后提交，否则回滚排查。移除环境注入和本机密钥副本，重启 UM，核验无法续票并等待存量短票过期，保留审计。

```sql
UPDATE app.integration_credential
SET status='REVOKED', revoked_at=now(), policy_revision=policy_revision+1
WHERE id=1 AND tenant_id='local-v12' AND app_code='um-assistant'
  AND biz_system_code='user-mgmt' AND issued_by='v07-s7-local-fixture'
  AND status='ACTIVE';
```

## 回归

- UM 离线 Maven 打包、实际 JAR 类路径下 AssistantTicketCheck、前端 build:prod 通过。
- AP SDK 构建、vue-tsc --noEmit、四组定向 Vitest 共 16 项通过。运行 web/tests/assistant-sdk-split-check.mjs 的 [17 项浏览器检查](sdk-regression.json) 全通过。可设 ASSISTANT_EVIDENCE_DIR 指向临时目录。
- 启动本地 UM Vite 和 SDK 后，从 AP 根目录运行 `node docs/evidence/V-07/embed/component-check.mjs`。已验证加载重试、真实 SDK 挂载、回调隔离及卸载。该检查的固定假票仅用于请求断言。
