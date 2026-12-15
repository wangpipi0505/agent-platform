# M4 离线诊断工作台本机浏览器验收

2026-12-15 在 Windows Chrome 158.0.8127.109 执行台账 17、18 的 A8/A9 工作台验收。复跑脚本位于 [live-diagnostic-workbench-browser.mjs](../../../web/tests/live-diagnostic-workbench-browser.mjs)。前端以 `53430f56` 的 Web 和契约为基线，装配下表中的候选页面。浏览器经本机 Vite 和实际网关访问 Authority、App 管理和 Monitor，服务使用回环隔离的本机 PostgreSQL 16 与 Redis。正式 IAM 从本机目录夹具核验租户与主体并颁发 RS256 会话票据，测试宿主通过管理端现有门户接口提供票据。开发认证与请求 mock 均关闭。

## 候选来源

| 页面源码 | SHA-256 |
| --- | --- |
| `web/admin/src/router.ts` | `4c97e6008e241b400d905e88c618198857a029db35614369a76af05d4fabe09b` |
| `web/admin/src/page-access.ts` | `6fd0faf2750d86afa8e654f31ae1d47b1109fda47c4f68e4f7fbd0de09b14abf` |
| `web/admin/src/pages/DiagnosticWorkbenchPage.vue` | `739c71b27507643799aa3bb8e340eea5a4817f6bf6ece608589b55a06900a138` |

| 运行 JAR | SHA-256 |
| --- | --- |
| `authority-service` | `800f85bde34f6d6e22a6ef3befe40b98a8519d784200d422a909e8323970f5d2` |
| `platform-gateway` | `dae8cd7425396d414c4184caf7f3cebcb2a19784854e326cbb24da4cc818835a` |
| `monitor` | `e23d34f6cbe570724629e20b44b1d4d680232f076f220057cea444a5f4542700` |
| `app-management` | `7cdd99cb7d6f12e22515fea69556aa08b7177db01d0da3d609600ab13cbbdd53` |

## 实测结果

| 用例 | 观察结果 |
| --- | --- |
| 工作台登录与导入 | 真实门户会话返回 HTTP 200，租户 `diag-formal-a`、操作者 `diag-admin`。选择 M2 实际签发的默认脱敏归档，未勾选未签名确认，导入 HTTP 200。报告读取返回 `SIGNED`、原始归档摘要和四项文件。页面展示原始报告与运行标识。 |
| 归因与证据 | 分析返回 HTTP 200，规则版本 `1.0.0`，Top1 为 `AUTH_CREDENTIAL_INVALID`，置信度 99%。页面展示“模型端点拒绝认证”、`/error/code` 对应的 `MODEL_AUTH_FAILED` 和两条核对建议。 |
| 保存与重开 | 将评估置为“已确认”，填写核对记录和授权工单 `OPS-401`。PUT 结论传入期望修订 0，返回 HTTP 200、`CONFIRMED` 修订 1。重新点击“查看报告”后，结论、备注、工单、根因和修订与落账结果一致。 |
| 实际浏览器下载与验签 | 导出 HTTP 200，类型 `application/zip`。Chrome 保存的 2102 字节与原始网关响应逐字节一致，计算出的 SHA-256 等于 `X-Diagnostic-Archive-Sha256`。用平台公钥单独验签成功。清单签名覆盖两项内容文件，两项长度与摘要均重算通过。结论关联原始导入、报告、运行、归档及清单摘要。 |
| 未获诊断授权 | 同租户的 `diag-unregistered` 经正式门户会话进入工作台，填写同一导入编号。报告、归因和结论三个请求均返回 HTTP 403 与 `DIAGNOSTIC_ROLE_REQUIRED`，无响应数据。页面提示联系管理员，未展示报告内容或人工结论。 |
| 下游连接 | 运行、模型和技能指向同一本机 TCP 计数器。计数器先记录一次正向探测，浏览器用例结束后无新增连接，回执为 `M4_BROWSER_BUSINESS_OUTBOUNDS=0`。门户会话正常读取 App 管理服务的授权投影。验证结束后关闭本轮服务、监听和浏览器会话。 |

本轮关联证据如下。

- 报告 `report_bb044fff0d014ff0aa57d8588e27eb0f`，运行 `r_8c108cac60384a1c9f7a9baae032733e`，导入 `di_a2a9b124197749a98d1639b0c0caa596`。
- 原始归档 `sha256:b81fdbfcbfa580ffb286fa8720ffc7756c65802eb29d7461d5478597c92c2972`，清单 `sha256:662b6ff747f791219fd9f422efbd824b74c1ef6c4141429254f9132f3c365f1d`。
- 签发结论 `dc_0fa379ec7e804bf28aeed3a5e00772ea`，浏览器保存 `diagnostic-conclusion-di_a2a9b124197749a98d1639b0c0caa596-v1.zip`，摘要 `sha256:4a28ab6a17bc4b92d4ef716e3644cef0b697e89b3209a7de744a4691fc2b3dde`。
- 浏览器 JSON 回执和截图位于本机忽略目录 `.local/m4/workbench-browser/output/verified/` 和 `.local/m4/workbench-browser/output/denied/`。独立验签回执 `M4_BROWSER_SIGNATURE=Ed25519:PASS manifest-and-two-entries:PASS conclusion-linkage:PASS`。

## 复验方式

将本机 Authority 签发给受权操作者的本地测试会话票据通过 `AGENT_M4_BROWSER_TICKET` 提供给脚本。在全新导入上使用同一个签名归档测试修订 0 到 1。换用同租户未登记诊断来源的操作者票据，以 `--denied-import` 指向前一轮导入编号复跑。

```powershell
node.exe web/tests/live-diagnostic-workbench-browser.mjs --origin http://127.0.0.1:25186 --archive .local/m2/diagnostic-profiles-aead46ec/redacted.zip --output .local/m4/workbench-browser/output/verified --tenant diag-formal-a --principal diag-admin --source customer-site --expected-top1 AUTH_CREDENTIAL_INVALID --work-order OPS-401
node.exe web/tests/live-diagnostic-workbench-browser.mjs --origin http://127.0.0.1:25186 --output .local/m4/workbench-browser/output/denied --tenant diag-formal-a --principal diag-unregistered --source customer-site --denied-import di_a2a9b124197749a98d1639b0c0caa596
```

五类故障全量、渠道归档篡改和离线客户端归档回读使用正式网关与 CLI 的独立证据。[A8/A9 后端验收](m4-diagnostic-attribution-conclusion-20261215.md)
