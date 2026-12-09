# U04 证据索引（一站式快速构建向导——从接口文档到嵌入代码）

- 基线：分支 `feat/u-batch-20261209`｜实测起点 @ `cdf6bff9`（2026-12-09；工作区当时含 U10/U05 泳道在途改动，U05/U10 于本卡执行期间先后入轨，交付对照以提交时 HEAD 为准）
- 实现锚点：
  - 纯逻辑层：`web/shared/quick-build.ts`（readonly 预填/契约预填默认值/入参合成与合成兜底/评测骨架/SCHEMA 绑 outputSchema/提示词生成说明/出票代理与嵌入 HTML 模板/documentSha256 草稿续接关联/验收回包归一）
  - 八步向导：`web/admin/src/pages/quick-build/QuickBuildWizard.vue`（复用 U07 Wizard+SchemaForm；①el-upload/粘贴≤1MiB→preview→②勾选操作（supported 徽标+readonly 预填+requiresAuth 管理员提示）→③SchemaForm 契约卡（errorSemantics 默认一条通用业务错误映射）→④保存门预检+import-openapi create（失败逐操作列原因）→⑤模型自检前移+逐技能 connection-test→acceptance→验收通过自动发布→⑥应用配置+提示词自动生成（复用 /admin/prompt-template-drafts/generate，P3 草稿→可编辑预览→人工确认）→⑦骨架（合成兜底）→数据集→候选评测自动跑→预检→确认发布（DangerConfirm 展示对象与 digest）→⑧凭据签发（secret 仅一次展示、不落本地）+三段一键复制）
  - 入口：`web/admin/src/pages/AppsPage.vue`（页头「从接口文档构建」按钮，权限同创建 v-permission 'edit'；fullscreen 对话框宿主，destroy-on-close+localStorage 草稿续接）
  - fixture 契约追加（mock，按域追加不改写）：`web/shared/mock-transport.ts`（prompt-template-drafts/generate、model-entries/{id}/test、integration/credentials POST 签发、OpenAPI 参数并入 inputSchema）、`web/shared/mock-runtime-extensions.ts`（评测判分 SCHEMA 断言支持）
  - 测试：`web/tests/quick-build.test.ts`（14 例纯逻辑+接线锚点）、`web/tests/quick-build-wizard.test.ts`（2 例真实 SFC 挂载：恢复条→step/表单回放→el-steps active 同步→预览自动重解析沿用勾选）

## 逐判据证据

| 编号 | 复现命令/方式 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U04-01 基准步数 | fixture（`npx vite --config admin/vite.config.ts --mode mock --port 25190`）浏览器逐屏走查；清单见 `U04-01-step-count.md` | `U04-01-step-count.md` + `U04-01-run2-step*.png`（18 张）+ run3 复验 3 张 | 全程（3 草稿创建→验收→发布 v1→片段复制）实测 **12 步**（口径：点击/回车/确认）；超 10 的 2 步均为红线动作（DangerConfirm 二段确认、凭据显式复制），详见清单差距说明 |
| U04-02 草稿过保存门零契约错误 | ④创建走同一套 `buildOpenApiImport` 保存门（本地逐操作预检+服务端）；`cd web && npx vitest run tests/quick-build.test.ts`（「prefilled contracts pass the existing save gate」等用例） | step07-drafts（导入成功 3 草稿 DRAFT）；quick-build.test.ts 全绿 | run2/run3 两轮 3+3 草稿经 connection-test→acceptance **零契约类拒绝**（无 TOOL_READONLY_CONFLICT/SCHEMA 类拒绝）；验收通过即自动发布成功（服务端复核验收证据） |
| U04-03 提示词自动生成并绑定 | ⑥「确认说明可对外发送并生成草稿」（POST /admin/prompt-template-drafts/generate，说明=技能职责清单+业务说明）→可编辑预览→保存；编排页回看 | step10-prompt-generated（生成说明含三技能职责+生成来源留痕）；`U04-03-orchestration-prompt-bound.png` | 内联系统提示词已保存并在编排页可见（内联提示词卡片，含技能职责要点，人工可编辑）；生成来源留痕展示（技能清单+业务说明字数） |
| U04-04 评测骨架收敛+改错可定位 | ⑦自动骨架（3 正例 SCHEMA 绑 outputSchema）→fixture 首跑 ACCEPTED（step12-evaluation：case-1/2/3 全部通过）；故意改错：发布集成页手工用例 EXACT 预期 `{"ok":true,"deliberately":"wrong-assertion-u04-04"}` → REJECTED | step12-evaluation；`U04-04-broken-assertion-filled.png`、`U04-04-rejected-report.png` | 首跑 **ACCEPTED**（依赖 U01 首判收敛；fixture 判分追加 SCHEMA 支持）；改错断言后报告 **评测未通过（通过 0/失败 1）**，失败项定位到用例（「普通用例·输出不符」+ 查看用例运行链接 eval-case-925） |
| U04-05 嵌入片段可用 | ⑧三段模板按本应用填好（appCode/credentialId/allowedOrigins 预填）；对话链路：v2 应用正式运行选择已发布技能→执行→run-923 工具调用节点 | step16-embed、step17-credential；`U04-05-v2-tool-selected.png`、`U04-05-v2-conversation-after.png`、`U04-05-run-detail.png` | 片段复制即用（占位符已填，allowedOrigins 提示在位）；fixture 完成一轮带工具调用的对话（run-923 SUCCEEDED，工具节点 run-923-tool 成功，输出含 skillCode/version/parameters）。**口径说明**：mock 演示端无 /embed/ticket 数据面，真实宿主 assistant.js+宿主出票代理无法在 fixture 全真联调，以「同引擎同链路 run 工具调用 + 模板占位核对」为等价证据，真实宿主联调见遗留 |
| U04-06 回归零新增失败 | `cd web && npx vitest run`；`cd web && npx vue-tsc --noEmit` | `U04-06-vitest-full.txt`、`U04-06-vue-tsc.txt` | vitest **699 passed / 1 failed（700 总数）**，唯一失败=既有环境性失败 `semantic-product-mounts`（ENOENT 外部 ontorepo 路径，基线豁免）；本卡新增 16 例（quick-build 14+wizard 挂载 2）全绿；vue-tsc **0 error**；对照口径：stash 对照（本卡改动移除后跑全量，失败集合相同，见回归报告段） |

## 回归报告（对照口径）

- 起点基线（任务下发口径）：674 passed / 1 failed（675 总数，U07 时点）。本卡执行期间 U06/U10/U05
  并行入轨，套件总量增长至 700；以「对照当前 HEAD 基线零新增失败」为准。
- stash 对照实测（本卡 tracked 改动 stash 后全量跑）：675 passed / 3 failed（678）——失败为
  semantic-product-mounts（既有豁免）+ U05 泳道当时未提交 WIP 测试 2 例（后随 U05 入轨修复）。
- 本卡改动在位最终全量：699 passed / 1 failed（700）——唯一失败仍为 semantic-product-mounts
  既有豁免；**U04 零新增失败**。vue-tsc 0 error。

## 遗留与豁免声明

1. **U04-01 步数 12（>10）**：超出的 2 步为 DangerConfirm 二段确认（平台危险操作纪律）与凭据
   显式复制（凭证红线）；压步路径见 `U04-01-step-count.md` 差距说明，不建议以合并红线动作换步数。
2. **U04-05 fixture 等价口径**：mock 无 /embed/ticket 数据面，宿主 HTML 的真实出票联调（真实
   assistant.js + 宿主后端）未能在 fixture 全真执行；已交付同引擎工具调用对话（run-923）+ 模板
   占位核对，真实宿主联调建议随部署清单另测。
3. **恢复路径两处缺陷修复（走查中发现并修复，单测锁死）**：③契约卡模板对 preview 未返回时的
   `opByForm(...)` 未做可选链（恢复场景渲染中断→chrome 冻结）；恢复会话验收运行时结果清空导致
   ⑦骨架为空（改为以草稿 boundSkills 回显口径 `effectiveSkills`）。见 quick-build-wizard.test.ts。
4. **同一文档重复导入**：真实后端同编码 409（SKILL_CODE_CONFLICT）由 ④逐操作原因呈现，需人工改
   编码回③修（mock 无冲突校验，未在 fixture 演示该分支）。
5. **非 ADMIN 提示**：requiresAuth 操作与 ⑧凭据签发对非 ADMIN 显式「此步需管理员」横幅+转交说明
   （ADMIN_HANDOVER_NOTE），mock 以 ADMIN 走查未截图该分支；逻辑由 quick-build.test.ts「requiresAuth
   操作必须有 authRef；非管理员配不了认证引用」锁定。
6. **U13 主题参数**：⑧嵌入 HTML 预留入口未加主题参数字段（卡面为「可跳过」预留项）。
7. 走查期间 vite HMR 中断属开发环境噪声（run2 中段一次），恢复走查即演练了「草稿恢复从⑦续接」
   路径（step12a-restored7 截图）。
