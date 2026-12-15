# 内置 DOCX FLOW 本机核验

纯流程的内置目录引用沿用已冻结的版本、注册记录 ID、契约 SHA 和来源状态。FLOW 的原有准入继续拦截模型、提示词、工具词表、流程节点直接引用技能以及未获授权的原生 SKILL 节点。单独确认的计划仍由原目标和执行准入处理。

基线 6 项中 2 个新例按预期失败。带有效的显式计划技能和目录默认项时，旧 FLOW 规则拒绝快照。两项均显式声明时，旧规则又没有识别被篡改的目录来源。修复后本机 14 项通过，失败 0、跳过 0。其中能力来源冻结 4 项使用专用 PostgreSQL 16.16，继续覆盖能力包流程。新拒绝用例覆盖目录状态和修订漂移、技能 SHA 漂移，以及流程模型、模型词表和直接技能节点注入。

首次本机候选 Engine SHA-256 为 `fc59352cd383908c8198060c625d32e64ce0745069ef588190de96dec0c69b16`。旧失败与修复后实际 Maven 回执在 `.local/b2-ex10-auth/builtin-flow-red.log` 和 `.local/b2-ex10-auth/builtin-flow-green.log`。

## 旧目录与新版流程的正式回执

| 检查 | 本机实际结果 |
| --- | --- |
| 评测、预检和发布 | `builtin_docx_pilot@2` 的草稿修订为 7，候选 SHA-256 为 `d63227171bf24403bb17d4dcbcfe31e9ed4a57d62f9df8d686757209fb060b2d`。评测 `er_f79c4d5e-e2d6-4012-a618-827027bc3f9e` 为 ACCEPTED，预检 `pc_b2960f68-2988-446c-88e4-bbeeef399581` 通过，沿正常入口发布。DOCX 读为 App 自选 PLAN 加同版目录来源，DOCX 写为仅目录来源。两项均固定技能 v1，App@1 读取内容完全相同。另一主体读取目录 403，文档请求 0。 |
| 真实计划读取 | 任务 `task-d640a7397724429f9d21`、运行 `r_aef300df55cf4be39c4a0bd463ec713d`。确认计划前后直至执行入口均无文档请求。随后真实 DOCX 读恰一次 HTTP 200，5 段与合成源金样一致。调用按 SHA-256 `ef1b0deecd30ad66b2097b90f9de37683b0944692e3770bcf2aa45886079cd49` 核对注册版本 15，结果摘要 `77a12410602982ec3ef9ca0a2cb1af22529379ea5fba4a365103c292bf801a13`。另一主体取历史任务结果 403，计数未变。 |
| App 级停用 | 试点 App 专用入口停用仅目录来源的 `doc_docx_write`，重复请求返回原回执。另一主体操作 403。评测 `er_2f862df6-fcde-44ae-b10b-46099f4f6e68` 和预检 `pc_e6e619da-ed39-4516-9e87-272473072c92` 通过并形成 `builtin_docx_pilot@3`。App@3 仅冻结可用的读技能，写技能保留停用来源，平台目录写技能继续启用。旧 App@2 内容逐项相同。文档请求 0。 |
| 平台紧急停用与恢复 | 另一主体急停 403。管理员将 `doc_docx_read@1` 从目录修订 3 停至 4，重复操作返回原回执。旧已确认计划提交执行后，任务 `task-28a161d25a8b4c0ca128` 的子步骤在派发前失败，正式 `STEP_FINISHED` 事件记录 `BUILTIN_SKILL_PLATFORM_DISABLED`，业务出站 0。期间 App@2、其原成功任务结果和 ACCEPTED 评测报告逐项相同。目录修订 5 已正常恢复启用。 |

本机隔离试点保持 App@3 的显式停用结果和原技能 v1。候选环境的正式回执位于 `.local/b2-ex10-auth/builtin-flow-publication.log`、`.local/b2-ex10-auth/builtin-flow-governance.log` 和 `.local/b2-ex10-auth/builtin-flow-governance-retest.log`。首轮紧急用例已拦住执行，测试当时从任务摘要取不到原因码，正式事件复查与复跑均确认了拒绝原因。
