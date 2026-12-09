# U10 证据索引（提示词模板管理补全——编辑/试渲染/发布/概念引导）

- 卡号：U10（模块 A 构建体验）｜执行日期：2026-12-09｜阶段二泳道 F
- 基线：分支 `feat/u-batch-20261209` @ `e3b60bbb`（实测：2026-12-09 @ e3b60bbb，工作区 clean 起步；本卡改动见提交 `U10: 提示词模板管理补全（编辑/试渲染/发布/概念引导）`）
- 并发说明：取证期间同分支有其他泳道提交（U06/U07 等），取证完成时 HEAD=`cdf6bff9`；本卡改动只涉三文件（PromptTemplatesPage.vue / resources/ResourceDetailPanel.vue / resources/CreatePromptTemplateDialog.vue），不依赖并发内容；回归按开工基线与收口 HEAD 双口径核对均为零新增失败。
- 改动文件：
  - `web/admin/src/pages/PromptTemplatesPage.vue`——概念引导条（卡面 §4 文案照抄，三段+链路小图，每环节可点击直达）、`?focus=<code>` 深链（U05 编排选择器「预览」跳转锚，不新增路由）、详情面板接线切换
  - `web/admin/src/pages/resources/ResourceDetailPanel.vue`——`kind="template"` 专属模板工作台（编辑正文/试渲染/版本对比/版本与发布四分区）；不传 kind 的 7 个页面（Skills/Apps/Providers/Entries/ModelManagement/Audit/Evaluations）走原通用只读分支，行为不变
  - `web/admin/src/pages/resources/CreatePromptTemplateDialog.vue`——提示语更新（指向编辑器分区的后续动作）；「按说明生成初稿」保留于创建弹窗（创建环节正文必填的既有约束），同时收编进编辑器（「AI 生成初稿」+生成来源留痕草稿备注）
- 实测环境：共享 dev 拓扑（gateway 18080→app/engine/skill/model/monitor，库=本机 25432 的 `agent_platform_u01_e2e`）；主 fixture=28410（model entry 1，应答 `base`）；AI 初稿 fixture=28411（model entry 2，应答固定 JSON 初稿）；model-gateway 以 `-Dagent.model.prompt-draft-entry-id=2` 重启（启动器 `.local/u10-dev-backend.ps1`，不入库）以启用 AI 初稿端点；取证脚本 `.local/u10-e2e.mjs`（不入库，复现命令见逐判据表）
- 前端 mock 走查：`npm run dev:mock`（VITE_MOCK=true，端口 25175）浏览器实走，截图文件名带 `-mock` 后缀；实栈走查截图带 `-live` 后缀（dev server 15200 → gateway 18080）

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U10-01 全流程页面化 | 1) AI 初稿：`curl -X POST /admin/prompt-template-drafts/generate`（说明+public 确认）；2) 全流程：`node .local/u10-e2e.mjs docs/evidence/2026-12-09-U10/U10-01`（六环节 API 面）；3) 实栈 UI 走查：浏览器 dev 登录 → 提示词模板页逐环节截图 | `U10-01/env1-*.json`（AI 初稿+创建 v1）、`env2-*.json`（修订 v2）、`env4-publish-v1.json`、`env5-app-*.json`（编排引用）、`env0-live-guide-and-list.png`、`env2-live-edit-codemirror.png`、`env5-live-publish-danger-confirm-v3.png`、`env5-live-release-after-publish-v3.png`、`env6-live-app-orchestration-promptref.png`、`env5-publish-danger-confirm-mock.png`、`env4-editor-variable-panel.png` | 通过：创建（含 AI 初稿：说明+可对外发送确认→生成→人工可编辑，页面内按钮+草稿备注留痕）→编辑（变量面板登记 `{{goal}}` 后保存为新草稿版本 v2，漏配被拦截：`env4-editor-variable-panel.png` 缺登记警示+一键登记）→试渲染（见 U10-02）→发布（DangerConfirm 显示版本号+完整 digest，见实栈截图）→编排引用（ChatConfig 模板下拉选「模板+精确版本」，实栈截图）→调试生效（见 U10-03 三轮调试）。六环节全程页面化，无接口补位 |
| U10-02 试渲染正确 | UI：模板详情「试渲染」分区 → 变量表单填值 → 试渲染所选版本；API：`curl -X POST /admin/prompt-templates/u10_render_demo/versions/1/render -d '{"variables":{"city":"上海","days":2}}'` | `U10-02/U10-02-render-two-vars-live.png`、`U10-02/U10-02-render-goal-live.png`、`env3-render-two-vars-api.json`、`env3-render-freeze-v1.json` | 通过：双变量模板（city 文本+days 整数）填「上海/2」→ 渲染结果「你是演示助手。请围绕城市 上海 生成 2 天的行程概要；先概览再逐日安排。」插值正确；分区标注可见：装配顺序（平台固定段灰显只读/模板段/规则·技能·运行时事实段）+模板段内固定文本与插值结果分块（插值块标注 `{{city}}`/`{{days}}`）；渲染请求与结果留痕页面可复制（请求 JSON+响应 JSON+复制按钮） |
| U10-03 冻结语义验证 | `node .local/u10-e2e.mjs docs/evidence/2026-12-09-U10/U10-03`（轮1 调试→发布 v2→轮2 调试→引用 v2 重建候选→轮3 调试→应用发布门禁提交）；事件/快照取证：`psql` 查 `engine.run.version_refs`（命令见下） | `U10-03/round1-v1-node-prompt.json`、`round2-publish-v2.json`、`round2-still-v1-node-prompt.json`、`round2-versions.json`、`round3-config-v2.json`、`round3-after-v2-node-prompt.json`、`run-version-refs.txt`、`publish-commit.json`、`publish-precheck.json` | 通过：应用候选冻结引用 v1（候选 sha `437f9da8…`，promptRefs v1）→ 轮1 调试 system 段=v1 正文（AI 初稿）；模板发布 v2（sha `b458f16b…`）→ 轮2 调试 **仍按 v1 执行**（system 段 v1 正文；`version_refs` 两轮均为 `promptVers{demo:1}`+`promptShas{sha256:7be21084…}`）；引用 v2 并重建候选后 → 轮3 调试按 v2 执行（system 段 v2 正文，`promptVers{2}`+sha `b458f16b…` 与发布返回一致）。应用发布门禁提交成功（`publish-commit.json` versionNo=1，NON_PRODUCTION+DEMO 环境证据显式确认）。两轮调试对照成立 |
| U10-04 版本对比与引用计数 | UI：详情「版本对比」分区任选 v1/v2；引用计数=面板头部+版本表引用列（`GET /admin/apps` 扫描 `config.promptRefs`，只读）；核对：`reference-count-scan.json` 与两张模板面板截图对照 | `U10-04/U10-04-version-diff-live.png`、`U10-04/reference-count-scan.json`、`version-diff-mock.png`、`U10-02/U10-02-render-two-vars-live.png`（u10_render_demo 头部「被 0 个智能体引用」） | 通过：diff 正确高亮差异（删除行红/新增行绿，差异数 3；digest 对照行=基准 v1 `7be21084d1cef093…` / 对比 v2 `b458f16b657f66a2…`，与发布接口返回及运行留痕 sha 一致）。引用计数抽 2 模板核对一致：`u10_freeze2_demo` 被 1 个智能体引用（悬停显示「U10冻结语义验证应用二（v2）」；扫描件 references 同口径）、「u10_render_demo」被 0 个智能体引用（无应用引用），计数=实际引用应用数 |
| U10-05 回归零新增失败 | `cd web && npx vitest run`；`cd web && npx vue-tsc --noEmit` | `U10-05/vitest.txt`、`U10-05/vue-tsc.txt` | 通过：vue-tsc **0 error**；vitest **674 passed / 1 failed**，唯一失败为既有环境性失败 `semantic-product-mounts.test.ts`（ENOENT 外部 ontorepo 路径，开工基线 660+1 同败同因，按编码与交付规范 §3 豁免；收口 HEAD 测试总数增至 675 系并发泳道新增用例，非本卡改动）。对照基线零新增失败 |

## U10-03 关键取证命令（engine.run.version_refs）

```bash
PGPASSWORD=<db口令> "V:/.tools/postgresql-16.15/pgsql/bin/psql.exe" -h 127.0.0.1 -p 25432 -U agent_v12 \
  -d agent_platform_u01_e2e -At -c \
  "select public_id, version_refs::text from engine.run where public_id in \
  ('r_20688bf1d0c14bccbc2cd6841dd51a55','r_38bc98d0d6cd491991571e326c2c6839','r_ee3820f176454d14b2a2d7cf7d4d73c3') order by started_at;"
```

输出=`U10-03/run-version-refs.txt`：轮1/轮2 `promptVers{u10_freeze2_demo:1}`+`promptShas{sha256:7be21084…}`；轮3 `promptVers{2}`+`promptShas{sha256:b458f16b…}`。

## 遗留与豁免声明

1. **AI 初稿入口双保留**：卡面 §2.6 为「从创建弹窗收编进编辑器」。实现为创建弹窗保留既有入口（创建时正文必填——`TemplateService.insert` 对空正文 400，纯 AI 流必须先有内容；且 `web/tests/prompt-template-creation.test.ts` 以创建弹窗文案为回归锚），同时编辑器新增「AI 生成初稿」+生成来源留痕草稿备注（P3 三律：AI 只产草稿→人工确认修改→保存为新草稿版本→既有发布门禁）。若需物理迁移入口，需同步调整创建约束与回归锚，建议随后续卡处理。
2. **草稿备注为页面态**：模板版本表无备注字段（`revise` 只收 content/variables/outputContract），生成来源留痕保存在编辑器草稿备注（本次会话内可见、可复制），不写库不臆造字段；生成事实同时留痕于生成接口请求（`env1-ai-draft-response.json`）。
3. **共享拓扑复用与 model-gateway 重启**：取证复用同分支已在运行的 dev 拓扑（库 `agent_platform_u01_e2e`，U01 泳道遗留）；仅重启 model-gateway 追加 `-Dagent.model.prompt-draft-entry-id=2`（AI 初稿端点要求配置提示词草稿模型条目，其余参数与原启动一致），并新建 provider `u10_ai_draft`（28411 fixture）+条目 2，均为增量数据不影响他卡证据。
4. **应用发布环境口径**：`publish-commit.json` 为 NON_PRODUCTION 目标 + DEMO 评测环境证据 + 显式确认（`environmentConfirmationRequired`）通过；生产目标（PRODUCTION）下的 DEMO 评测会被 `EVALUATION_ENVIRONMENT_BLOCKED` 拦截——此为既有发布门禁语义，非本卡改动。
5. **试渲染分区标注为前端口径**：render 接口只返回模板段插值结果（`TemplateService.render`）；装配顺序五段（PLATFORM_FIXED→TEMPLATE→RULES→SKILL_CATALOG→RUNTIME_FACTS）为前端按 `PromptAssembler.Section` 语义标注，平台固定段/其余段在试渲染中灰显说明「运行时装配」，不伪造其内容。
6. **编排选择器升级（卡面 §2.5）归 U05 泳道**：本卡保证消费面——`GET /admin/prompt-templates/{code}/versions` 返回版本列表（含 status/variables/sha256），页面支持 `#/model/prompt-templates?focus=<code>` 直达模板详情（mock 与实栈均验证），ChatConfig 未改动。
7. **编译期并发干扰记录**：取证中段 vue-tsc 一度出现 2 error（`shared/components/SchemaForm.vue`，泳道 E 在途未跟踪文件）；收口时该泳道已提交修复，终检 `U10-05/vue-tsc.txt` 为 0 error。
