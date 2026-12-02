# E2 按业务说明生成提示词初稿

2026-12-02。源提交 `4cbb9bf2d603fcdfbab8f2334d267722584bf05c`。authority-service、app-management、platform-gateway、frontend 使用 `prompt-description-20261202-4cbb9bf2`，model-gateway 使用 `prompt-description-20261202-427b94f1`。切换后八个业务容器健康，engine、skill、monitor 的容器 ID 保持一致。

生成路由 `POST /admin/prompt-template-drafts/generate` 使用构建权限及拒绝审计。E2 实查 DeepSeek `deepseek-flash` 条目 1 启用，信任标签为 `public`。模型网关沿用配额、数据标签匹配及调用审计。生成仅回填当前表单，保存和发布独立操作。

| 验证项 | 结果 |
| --- | --- |
| 入口验证 | 未登录 HTTP 401。网关通过受信回环反代恢复原始 HTTPS 协议、主机和端口。同源未登录写请求 401，异源写请求 403。本人未声明公开的请求返回 HTTP 400，代码 `PROMPT_DRAFT_CLASSIFICATION_REQUIRED`。 |
| 设备报修软件 | 正常登录后提交公开描述，真实生成返回 200。正文含报修、设备编号、工单要求并填入当前表单。 |
| 合同台账业务 | 正常登录后提交另一份公开描述，真实生成返回 200。正文含合同、履约、临期相关要求，两份正文摘要不同。 |
| 确认与留存 | 修改说明后需要重新确认公开。取消表单，测试未创建模板。 |
| 调用审计 | PostgreSQL 确认最终两次生成调用完成并登记用量。初次请求耗尽 1600 输出预算且正文为空。按已配置 DeepSeek 调整独立生成模式及预算后复测。 |

[浏览器验证回执](browser-result.json) · [模型调用审计摘要](egress.txt)

- 前端 `npm --prefix web test`，85 文件、651 项通过。类型检查和控制台构建通过。
- JDK 21 以 `-Dtest=PromptDraftGeneratorTest,PlatformBuildRoutesTest` 打包四服务，10 项定向验证通过。
- `node scripts/verify-routes.mjs --service=model` 通过。全仓校验保留 app／engine 原有静态扫描缺项。
- R-22 正式发布门禁待核对。
