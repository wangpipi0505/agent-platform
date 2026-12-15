# 台账 36 本机浏览器替代与脚本归档

2026-12-15。平台候选取 `7c4271c3c763ca6ca9e13f139fb4ef0337a4b51c`。管理端下载及 OpenAPI 导入已使用参数化浏览器脚本复验，两个固定走查脚本以原始 Git blob 归档。

## 环境和覆盖

本机 Chrome 经 Vite 转发到私有 WSL 回环网络中的真实 Gateway、Skill、Engine 和平台配套服务。数据库为新建 PostgreSQL 16.16，Redis 和 MinIO 使用同一隔离环境的真实进程。浏览器走现有本机开发登录，`VITE_MOCK=false`。HTTP 输入由仓库已有 `LargeResultFixture.java` 提供，仅监听本机回环。浏览器正向用例使用真实路由与真实请求，无响应拦截。访问已有平台数据库和 E2 的次数均为 0。

| 场景 | 当前浏览器结果 |
| --- | --- |
| 管理台运行详情下载 | 从两次新建且成功的受控运行分别进入 `/runs/{runId}`。点击实际“下载附件”，两次都命中对应的 `/admin/artifacts/{id}/download` 并返回 200。下载事件中的文件名与服务端 `Content-Disposition` 一致。HTTP 响应字节与 Chromium 实际下载的字节逐段相同，大小和 SHA-256 与运行记录相符。 |
| OpenAPI 首段 | 空文本出现用户提示，预览请求数为 0。通过真实文件输入上传 JSON，预览 200。`readResult` 可选，`unsupportedHead` 禁用且在页面显示诊断“当前JSON结果适配器不支持HEAD/OPTIONS/TRACE”。选中 GET 后进入补充操作。 |
| OpenAPI 建稿与受控连接 | 缺服务地址时出现提示，草稿提交请求数为 0。通过实际表单提交且请求 `includeOps` 仅含 `readResult`，两次返回真实 DRAFT，随后打开当前版技能详情并通过 GET 200 读取。当前详情使用“连接调试”的 JSON 输入，发起两个受控运行并分别在运行详情核对终态和产物。 |
| OpenAPI YAML 换文档 | 从补充操作返回，粘贴 YAML 后旧操作列表立即清空。真实预览返回 200，显示可导入的 `yamlResult`。 |

两次通过的下载使用不同的 run 和产物 ID。受控结果来自相同的确定性夹具，摘要因此一致。

| 动态运行 | 动态产物 | 浏览器文件名 | 字节数 |
| --- | --- | --- | ---: |
| `r_83131ebeaf5d46e08bfc109c8998c9fd` | `art_2ef9cf9781364658abb295e4ca7862f7` | `art_2ef9cf9781364658abb295e4ca7862f7.json` | 5,242,926 |
| `r_75dc3f48c5c54e6e9768a9555bf68775` | `art_6bf15ac6ed1d460eba8afe51c940d5cd` | `art_6bf15ac6ed1d460eba8afe51c940d5cd.json` | 5,242,926 |

两次 MIME 均为 `application/json`，SHA-256 均为 `c4d407e5c01c46cc6c66145a1c43f3391ba86a6c129ac91080e0118aaa9f3edc`。运行记录未声明命名字段时，验收使用实际下载响应中的文件名。当前错误提示由页面级消息组件显示，浏览器脚本按页面级提示核对空文档与缺服务地址。

## 当前运行入口

从 `web` 目录运行。以本机隔离服务启动正常 Vite 管理端，设置 `VITE_AUTH_MODE=dev`、`VITE_MOCK=false`，并令 `AGENT_GATEWAY_URL` 指向本机网关。受控连接从同一后端网络访问 `LargeResultFixture.java` 的回环端口 `28412`。以下 `25183` 为本次实测前端端口。

~~~powershell
npx --offline --package @playwright/cli playwright-cli -s=openapi-live open 'http://127.0.0.1:25183/?scenario=controlled' --browser=chrome
npx --offline --package @playwright/cli playwright-cli -s=openapi-live run-code --filename=tests/live-openapi-import-browser.js
npx --offline --package @playwright/cli playwright-cli -s=openapi-yaml open 'http://127.0.0.1:25183/?scenario=yaml' --browser=chrome
npx --offline --package @playwright/cli playwright-cli -s=openapi-yaml run-code --filename=tests/live-openapi-import-browser.js
npx --offline --package @playwright/cli playwright-cli -s=admin-artifact open "http://127.0.0.1:25183/?run=$dynamicRunId" --browser=chrome
npx --offline --package @playwright/cli playwright-cli -s=admin-artifact run-code --filename=tests/live-admin-artifact-browser.js
npm run test -- tests/openapi-import.test.ts tests/artifact.test.ts --maxWorkers=2
~~~

用 `scenario=controlled` 结果中的 `runId` 赋值 `$dynamicRunId`。OpenAPI 脚本还支持 `preview` 和 `draft`，可单独完成首段或持久化草稿。浏览器日志保存在工作树 `.local/q36/` 的 `openapi-preview-final.log`、`openapi-yaml-final.log`、`openapi-controlled-current.log`、`openapi-controlled-second.log`、`artifact-browser-final.log` 和 `artifact-browser-second.log`，截图在 `.local/q36/output/playwright/`。补充 Vitest 在当前工作区实测 9/9。

## 归档与历史回执

归档前检查了 `web/package.json`、`scripts`、`.github` 和 `ci` 的执行引用，本次移动的两个脚本均无执行依赖。其余引用保留在历史走查报告、源码核对快照和质量台账。原位置可从提交 `156335302e8cb8da9aba903e9b6bf3bcc55ce27c` 恢复，归档版的 Git blob 与该提交完全一致。

| 原路径 | 归档与原始回执 |
| --- | --- |
| `web/tests/live-artifact-download-check.js` | Git blob `1c6b106152ec0a1808c31c21ff98a5795e8b001f`。[归档脚本](../../../web/tests/archive/live-artifact-download-check.js) · [历史前端报告](../frontend-report.md) · [历史下载回执](../frontend-artifact-download.json) |
| `web/tests/openapi-import-start.js` | Git blob `156b50260ff424a51e2685a4ee0744eaa5fa443c`。[归档脚本](../../../web/tests/archive/openapi-import-start.js) · [历史导入报告](../frontend-openapi-report.md) · [历史预览截图](../frontend-openapi-preview.png) |

WebApp `/v1` 下载、`LAST_REAL` 和 OpenAPI 的独立错误与网络走查脚本保留在现有路径和历史证据中。当前受控运行使用实际回环 HTTP 夹具。
