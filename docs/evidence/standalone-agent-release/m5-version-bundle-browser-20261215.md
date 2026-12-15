# M5 版本记录导出离线包的本机验收

2026-12-15 完成台账 19 的版本页入口及本机验证。浏览器从应用工作区的“版本记录”选定已发布版本，再选择 lite 或 full，查看签发回执及四项下载。入口沿用正式门户的 `agent.publish` 能力，网关与 App 管理服务再次核对租户、主体、应用作用域、版本和候选摘要。

## 候选与环境

后台冻结到 `9979f820` 并独立构建。前端从同一提交的 Web 与契约装配下面三个候选文件。使用 Windows Chrome 158.0.8127.109，经回环 Vite 和正式网关访问 Authority、App 管理、Monitor、Skill Registry、独立 PostgreSQL 16 与 Redis。Auth 使用 RS256 和平台委托，目录主体为本机夹具。导出、下载和签名校验使用真实服务。

| 前端候选文件 | SHA-256 |
| --- | --- |
| `web/admin/src/pages/workspace/AppOverviewPanel.vue` | `e4a3367284452cfd14a8f8cc769ccd25dc87132d2d54f85ce4312dbb90ae86b1` |
| `web/admin/src/pages/workspace/VersionBundleExportDialog.vue` | `a874267b69cc0e86bbdc5b2c419f3bb9dcab9e83e9c1c71935b17f4c97dd2922` |
| `web/shared/api-bundles.ts` | `d4e15802dc91aca757c0a442606453898fd24a6b68e3405aca3d4a717561b7d5` |

## 实测结果

| 项目 | 观察结果 |
| --- | --- |
| 两档签发 | `bundle-publisher` 以正式门户会话进入 `um-assistant`，从版本记录选择 v3。两次 POST 均携带该行候选摘要及明确档位并返回 HTTP 200。界面展示发布单号、评测来源、候选摘要、发布标识、内容摘要、归档摘要与信任版本。 |
| 实际下载 | 每档均点选四个按钮完成浏览器下载。八个 GET 均为 HTTP 200、`application/octet-stream`、`no-store` 附件响应。浏览器保存的字节逐项等于网关响应，归档 SHA-256 与签发回执、`SHA256SUMS` 一致。信任清单版本为 1，分离签名为 64 字节。 |
| 离线复验 | 在另一只有回环接口的命名空间，用独立预置根和浏览器下载的信任清单及分离签名复验。两档均返回 `accepted=true`，输出与对应浏览器回执的档位、发布标识、内容摘要和归档摘要一致。 |
| 权限拒绝 | 同应用只读者 `bundle-reader` 和作用域仅覆盖另一 App 的构建者 `bundle-scoped-builder` 均使用正式 IAM 会话。浏览器实际请求导出和已知成品下载共四次，均返回 403 `PLATFORM_CAPABILITY_DENIED`，页面均未出现导出入口。 |
| 草稿空态 | 经正式 App 创建接口建立独立草稿 `bundle-ui-draft`。版本读取返回空列表，页面显示未发布提示，本次浏览草稿没有发出 Bundle 请求。 |
| 部署关闭 | 仅在本机候选停用 App 导出配置，重新点击已发布版本的导出。真实 HTTP 404 返回 `BUNDLE_EXPORT_DISABLED`，界面说明当前部署未启用离线导出，仍保留选项供重试，无下载入口。 |

来源发布单为 `v07-um-5`，评测 `er_4d172493-faf0-453f-9409-c485b7cb3cbe`，来源环境 `DEMO`，候选摘要 `d6c5a16599a6fbf09d6b75619974b752f926ae8f1c27710bd38873e422b6e3b6`。两档共用内容摘要 `sha256:88aa6fbc38806ffda674c174c2c3664c2714a67d2dff68a75d4ededf4328f2f9`。

| 档位 | 发布标识 | 归档 SHA-256 | 归档字节 |
| --- | --- | --- | --- |
| lite | `sha256:d82131def7e63e1365eaefbbac826c14167474391b0ef87c14d0e8440f51d3cd` | `sha256:596faf8f3e01f51af11156d2f5102e1eb2f8686de7f25d70ee925b40d92e4447` | 4651 |
| full | `sha256:2e2ea4af9329930312d7e5a67700bb44dbbe0d1b02e23eacae5d21ae9b9c55e0` | `sha256:edbacba1b562167e907d1b79b10f233ce736b29277505f26c424f31e1b84189b` | 4651 |

## 复跑

通过 `AGENT_VERSION_BROWSER_PUBLISHER`、`AGENT_VERSION_BROWSER_READER` 和 `AGENT_VERSION_BROWSER_SCOPED` 向脚本提供本机测试会话票据。只读和受限构建者票据各用于对应拒绝用例。`--disabled` 单独在本机关闭导出的候选上执行，仅需发布者票据。

```powershell
npm --prefix web run test -- tests/bundle-export.test.ts tests/portal-auth.test.ts
node.exe web/tests/live-version-bundle-browser.mjs --origin http://127.0.0.1:25211 --output .local/m5/version-bundle/verified --tenant local-v12 --app um-assistant --version 3 --draft bundle-ui-draft --publisher bundle-publisher --reader bundle-reader --scoped bundle-scoped-builder
```

两份 Vitest 文件共 42 项通过。Vue 类型检查通过，管理台生产构建通过并报告既有分块大小与混合导入提示。浏览器脚本保存在 [live-version-bundle-browser.mjs](../../../web/tests/live-version-bundle-browser.mjs)，截图、下载和原始回执仅保存在本机忽略目录 `.local/m5/version-bundle/`。本回执覆盖版本页、签发、下载和离线验签。台账 19 的运行时交付介质、安装、轮换、升级及回滚由独立演练回执签收。
