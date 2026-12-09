# U04-01 步数清单（基准任务：样例 OpenAPI 走完全程含发布与片段复制）

- 计数口径（编码与交付规范 §5.5）：一次可交互动作 = 1 步（点击/回车/确认）；文本填充（粘贴文档、
  填 baseUrl、填 allowedOrigins、改写 JSON 正文）不计步。
- 样例：`U04-01-sample-openapi.json`（2 GET + 1 无副作用 POST，operationId：listDevices /
  getDeviceStatus / tagDevice）。
- 实测轮次：run2（2026-12-09，fixture=VITE_MOCK 演示端 http://127.0.0.1:25190，逐屏截图见
  `U04-01-run2-step*.png`）；run3 为第二轮复验（含 ⑤ 验收后自动发布技能的新链路）。

## 步数清单（run2，全程完成，共 12 步）

| # | 步 | 动作 | 证据 |
| --- | --- | --- | --- |
| 1 | 入口 | 点击智能体列表页头「从接口文档构建」（与「创建智能体」并列，权限同创建） | step01-entry |
| 2 | ① | 「下一步」（粘贴文档后自动解析预览：已解析 3 个操作，文本填充不计步） | step02-autoparse |
| 3 | ② | 「下一步」（支持项已默认全选；卡片展示 supported 徽标+readonly 预填徽标+diagnostics） | step03-operations |
| 4 | ③ | tagDevice 源码开关点击（进入源码模式；JSON 正文改写为 sideEffect=false 属文本输入不计步） | step05-source-open、step06-sideeffect-false |
| 5 | ③ | 「下一步」＝③→④合并执行：本地保存门预检＋import-openapi create 批量建草稿 | step07-drafts |
| 6 | ④ | 「下一步」（→⑤自动选模型+自检+逐技能 connection-test→acceptance→发布，全过自动进⑥） | step09-app-config（⑥入口截图，自检通过+三技能已绑定） |
| 7 | ⑥ | 「确认说明可对外发送并生成草稿」（复用按说明生成初稿链路；草稿入可编辑预览） | step10-prompt-generated |
| 8 | ⑥ | 「保存应用与配置」（→自动进⑦：评测骨架+数据集+候选评测+预检自动跑完） | step11-skeleton、step12-evaluation |
| 9 | ⑦ | 「确认发布」（DangerConfirm 展示发布对象与 digest） | step15-danger-confirm |
| 10 | ⑦ | DangerConfirm「确认发布」（第二段确认） | step16-embed（发布成功自动进⑧） |
| 11 | ⑧ | 「签发集成凭据」（biz/allowedOrigins 已预填；明文仅一次展示） | step17-credential |
| 12 | ⑧ | 「一键复制全部片段（凭据/出票代理/嵌入 HTML）」 | step18-copied |

## 对照 ≤10 的差距与说明

- 实测 **12 步**，超 2 步。差距全部来自两处平台红线动作，不可再压缩：
  1. 第 9+10 步：危险操作必须走 DangerConfirm 二段确认（台账 §7.5 / F1-3，原生 confirm 清零），
     两次点击同属一个「确认发布」语义动作；若判据口径允许按语义动作计数，则为 11 步。
  2. 第 11+12 步：凭据明文（secret）的复制保持显式动作（不自动进剪贴板），是凭证红线
     （secret 只展示一次、人工确认留存）的落地；「一键复制全部片段」已把三段复制收敛为 1 步。
- 已实现的其他自动化（对标基线 ≥25 步）：粘贴自动解析、支持项默认全选、readonly/契约全量预填、
  ③→④保存门预检与创建合并、⑤选型+自检+验收+技能发布全自动、⑥保存后⑦评测骨架/数据集/
  候选评测/预检全自动、发布成功自动进⑧、allowedOrigins/biz/应用编码名称自动预填。
- 遗留：如需进一步压步，可评估「签发成功后自动复制 ApiKey」（需判据侧认可凭据自动复制），
  预期 11 步；DangerConfirm 二段确认不建议合并。
