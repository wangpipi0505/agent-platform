# E2 提示词模板创建引导

2026-12-02，提交 `a25c48fa720697abad0d524bf12846b7de6b410b`。E2 前端镜像 `portal-prompts-20261202-a25c48fa`。控制台首页摘要与构建产物一致，助手静态资源沿用上一版产物，其余七个业务容器的容器 ID 对照一致。

| 验证项 | 结果 |
| --- | --- |
| 读取真实 E2 模板目录 | 通过实际 HTTPS、目录验证码及门户会话读取，列表 HTTP 200。 |
| 生成和编辑初稿 | 选择文本摘要生成正文及名称，未清空正文时再次生成禁用。 |
| 识别正文变量 | 在正文加 `{{topic}}` 后识别出一项默认必填文本变量。 |
| 保存和试渲染 | 浏览器本地夹具核对保存请求及版本读取，自动填入试渲染示例。输入「工程进度」后，界面显示完整渲染结果。 |
| 发布入口 | 浏览器本地夹具核对显式发布确认、精确 v1 请求和发布状态展示。 |

生命周期写入使用浏览器夹具隔离，E2 共享租户无联验模板写入。[浏览器断言回执](browser-result.json)

- `npm --prefix web test` 全套 85 个测试文件、652 项通过。
- `mvn -pl app-management,engine-runtime -am -Dtest=AppRulesTest,PromptTemplateSourceTest -Dsurefire.failIfNoSpecifiedTests=false test` 在 JDK 21 通过，共 10 项。
- `vue-tsc --noEmit`、控制台构建、E2 Nginx 与 Compose 验证通过。
- R-22 正式发布门禁待核对。
