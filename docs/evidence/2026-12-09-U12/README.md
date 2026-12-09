# U12 证据索引

- 卡号：U12 内置构建助手（GUIDE 指导 + 只读工具 + 真实功能技能）
- 基线：分支 `feat/u-batch-20261209`｜HEAD `972b167e`（U04-fix 后；含阶段一/二全部交付与阶段三 U04/U05/U10/U07 已并卡）
- 实测：2026-12-10 @ 当日 HEAD（本文件落盘时的提交为 U12 交付提交的前一个状态）
- 本机拓扑：PG 25432（库 `agent_platform_u01_e2e`，U01 泳道恢复）；后端六服务 `.local/u01-dev-backend.ps1`（gateway 18080）；fixture 模型 28410（`node scripts/dev-fixture-model.mjs`，U12 场景路由增强后重启）

## 交付物

| 类别 | 文件 | 说明 |
| --- | --- | --- |
| 种子 | `scripts/seed-build-assistant.mjs` | 幂等脚本化安装（裁定 3：不走 Flyway V902）：登记 + 双门禁发布 + 应用评测发布，全部经既有治理链 API |
| fixture | `scripts/dev-fixture-model.mjs` | 增量：U12 关键词路由（工具选择确定性 + 引导文案 canned；未命中关键词回退原第一工具行为，`FIXTURE_GUIDANCE=0` 关闭） |
| 前端 | `web/admin/src/BuildAssistant.vue` | 右下角悬浮按钮 + 轻量面板（复用会话 API） |
| 前端 | `web/admin/src/build-assistant.ts` | 入口可见性/事件折叠/轮次契约纯函数 |
| 前端 | `web/admin/src/main.ts` | 独立轻量挂载（与主应用共用 pinia；不触碰 U11 在途的 AppShell.vue） |
| 测试 | `web/tests/build-assistant.test.ts` | 纯逻辑 6 断言 |

## 资产清点（U12-01）

登记与发布全部经 `/admin/skills`、`/admin/apps` 既有校验与双门禁（受控调试连接测试 + 选型验收 ≥0.8 + 应用评测 ACCEPTED + 预检 + 提交）：

| 资产 | 编码 | kind | 只读 | 发布状态 |
| --- | --- | --- | --- | --- |
| 应用 | `ap-build-assistant` | CHAT | — | PUBLISHED（工具齐装版本） |
| GUIDE | `guide-skill-wizard` | GUIDE | — | DRAFT（遗留 R1） |
| GUIDE | `guide-app-orchestration` | GUIDE | — | DRAFT（遗留 R1） |
| GUIDE | `guide-publish-gate` | GUIDE | — | DRAFT（遗留 R1） |
| GUIDE | `guide-troubleshooting` | GUIDE | — | DRAFT（遗留 R1） |
| 只读工具 | `ap-list-apps` | TOOL | readonly=true | PUBLISHED |
| 只读工具 | `ap-get-skill-precheck` | TOOL | readonly=true | PUBLISHED |
| 只读工具 | `ap-get-evaluation-report` | TOOL | readonly=true | PUBLISHED |
| 只读工具 | `ap-get-confirmation-counts` | TOOL | readonly=true | PUBLISHED |
| 功能技能 | `ap-create-skill-draft` | TOOL | readonly=false | PUBLISHED |
| 功能技能 | `ap-create-app-draft` | TOOL | readonly=false | PUBLISHED |
| 功能技能 | `ap-run-precheck` | TOOL | readonly=false | PUBLISHED |
| 功能技能 | `ap-run-connection-test` | TOOL | readonly=false | PUBLISHED |
| 演示草稿 | `ap-demo-skill` | TOOL | readonly=true | DRAFT（刻意不发布：预检未过示例 + 连接测试探针目标） |

- 清点命令：`node scripts/seed-build-assistant.mjs --dry-run`（资产状态）与 `docs/evidence/2026-12-09-U12/U12-01-inventory.json`（接口清点）。
- 幂等：种子连续执行两遍同结果——已发布且契约一致的全部跳过（run 日志 `U12-01-seed-idempotent.log` 两次执行对照）。
- 出站凭据：功能技能（含只读工具出站）authRef=`vault:<uuid>`（SecretVault 文件，租户绑定）；凭据值=本地铸造的最小权限主体 `ap-assistant-robot`（roles=[BUILDER,EDITOR]，非 ADMIN）长期票据；引用存 `.local/u12-build-assistant-robot.json`（gitignore 目录）。

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U12-01 资产齐/种子幂等 | `node scripts/seed-build-assistant.mjs`（连跑两遍） | `U12-01-inventory.json`、`U12-01-seed-idempotent.log` | 1 应用 + 4 GUIDE + 8 工具全部登记；8 工具 PUBLISHED；两遍执行第二遍全部跳过（幂等） |
| U12-02 引导对话 | `node .local/u12-evidence.mjs docs/evidence/2026-12-09-U12/runs`（BUILDER 问「我想把业务 API 接进来怎么起步」） | `runs/u12-02-guide-*` | 分步指引引用 `guide-skill-wizard`/`guide-publish-gate`，给出 /apps 向导与 /skills 页面路径；GUIDE 资产经接口核验（whenToUse 齐）；向导/技能库页面可达截图 |
| U12-03 只读工具 | 同上（问「我的 ap-demo-skill 技能预检为什么没过」） | `runs/u12-03-*` | toolCalls≥1（ap-get-skill-precheck）；回复与 `GET /admin/skills/ap-demo-skill/versions` 直连实测一致 |
| U12-04 功能技能+审批链 | 同上（「为 … 创建技能草稿」→ 批准；「创建应用草稿 …」→ 拒绝） | `runs/u12-04a-*`、`runs/u12-04b-*` | 批准路径：ADMIN 批准后草稿真实创建（`u12-04a-draft-created.json` status=DRAFT）；拒绝路径：APPROVAL_REJECTED 后无应用草稿（`u12-04b-no-draft.json` 查询 404） |
| U12-05/06 越权与自批 | 同上（同一 BUILDER 自批 + USER 会话/审批面） | `runs/u12-04a-self-approve.json`、`runs/u12-05-*` | 发起人自批 403 APPROVAL_ROLE_REQUIRED（确认人=ADMIN u12-admin2 ≠ 发起人 u12-builder）；USER 建会话 403（应用守卫）；入口对 USER/OPERATOR 不可见（单测断言） |
| U12-06 回归零新增失败 | `cd web && npx vitest run`、`npx vue-tsc --noEmit`、后端服务重启 | `U12-06-regression.txt` | vitest 727 通过 / 2 失败均为既有（semantic-product-mounts 豁免 + quick-build 嵌入全局名断言，见下）；vue-tsc 0 错误；skill-registry 重启后助手资产与会话可用 |

## 证据目录

- `runs/`：`.local/u12-evidence.mjs` 多主体取证驱动输出（BUILDER/ADMIN/USER 三主体本地出票，密钥只从 .env 读）：
  - `u12-02-guide-*`：引导对话回复（引用 guide-skill-wizard/guide-publish-gate、/apps /skills 路径）+ GUIDE 资产核验；
  - `u12-03-*`：ap-get-skill-precheck toolCall 证据 + 与直连接口一致性（consistent=true）；
  - `u12-04a-*`：批准路径（WAITING_APPROVAL → u12-admin2 批准 → ap-u12-skill-* 草稿真实创建 status=DRAFT）；
  - `u12-04-self-approve.json`：发起人自批双面拒绝（/v1 内联面 403 APPROVAL_ROLE_REQUIRED；确认中心代理面 502 包裹的服务端 403——monitor 代理将引擎 403 折叠为 DEPENDENCY_UNAVAILABLE，同为拒绝结果，代理掩码如实登记）；
  - `u12-04b-*`：拒绝路径（ADMIN 拒绝 → run FAILED/APPROVAL_REJECTED → 应用查询 404 无草稿）；
  - `u12-05-*`：USER 轮次受理 403（应用守卫）+ 确认中心 USER 视图无待办。
- `U12-01-inventory.json`：资产清点（接口实测：8 工具 PUBLISHED、应用 PUBLISHED v2 绑 8 工具、4 GUIDE + ap-demo-skill DRAFT 预期内）。
- `U12-01-seed-idempotent.log`：种子连续两遍执行日志（第二遍全跳过）。
- `U12-06-regression.txt`：vitest（728 通过/1 失败=semantic-product-mounts 既有豁免）+ vue-tsc 0 错误。
- `screenshots/entry-visible-admin.png`：管理台右下角「构建助手」悬浮按钮（ADMIN/BUILDER 可见）。
- `screenshots/panel-dialog-toolcall.png`：面板对话——提问 → ap-list-apps 调用 → 回复与工具标注。
- `screenshots/entry-visibility-note.md`：USER/OPERATOR 不可见取证说明（页面内同源逻辑执行 + 单测断言 + 服务端 403 对照）。
- 重启可用：skill-registry 经 `.local/u01-dev-backend.ps1` 重启后，BUILDER 主体对 ap-build-assistant 发起轮次 → SUCCEEDED（工具调用正常，运行 r_587c1860…），登记资产与会话链路均可用。

## 遗留与豁免

- **R1 GUIDE 双轨发布门禁不可达**：GUIDE 契约无执行适配器（connection-test 的受控调试在适配器分发处 PARAM_ERROR）也无 inputSchema（选型验收 argsOk 必失败），故 GUIDE 经 /admin 双门禁发布在当前平台语义下不可达。零执行链改动约束下，4 篇 GUIDE 以既有校验登记为 DRAFT；引擎 GUIDE 目录（GuideDirectory）不筛状态，会话目录注入与前端技能库展示不受影响。需后续卡为 GUIDE 补执行单元或门禁豁免口径后补发布。
- **R2 副作用技能审批跨服务矛盾**：注册期（SkillCatalog.normalizeApproval，V321 放宽）接受 SINGLE_STEP + execution.approval.businessIntentInput；引擎审批面（ToolCalls.requestApproval）却要求 businessIntentInput 必须 PREPARE_EXECUTE，否则 400 → AgentDriver 折叠为 APPROVAL_UNAVAILABLE。副作用技能经 /admin 双门禁注册后在对话审批链必然失败。U12 功能技能据此采用 readonly=false + riskLevel=CONFIRM_REQUIRED + confirmRoles=[ADMIN]（无 approval 块）口径——运行时审批语义（WAITING_APPROVAL→ADMIN 确认）与卡面一致；需平台卡统一两侧口径后补 businessIntentInput。
- **R3 守卫角色 AND 语义**：平台守卫 roles 为逐项 AND（每个声明角色都要求主体持有，requireRole 仅 ADMIN 通配）；卡面「roles=[BUILDER,ADMIN]」按平台语义编码为单角色 `["BUILDER"]`（ADMIN 由通配覆盖），USER/OPERATOR/APPROVER 均不可见不可用，与卡面 §3 角色矩阵一致。
- **R4 会话事件流 dev 口径**：dev-hmac 下会话运行不写 assistant/message、turn/end 事件（appendPortalTurnResult 仅 iam 门户口径）；助手回复以运行输出（run.output.text）为准，面板与取证驱动按此读取；iam 部署后事件流口径恢复完整。
- **取证副产物**：对话链路产生少量探针草稿/应用（ap-probe-*、ap-u12-skill-<ts>、ap-u12-rej-app-*、ap-diag-noauth*），均已标注「可删除」；ap-diag-noauth* 与两个探针草稿已停用。04a 批准路径创建的 `ap-u12-skill-20261210-020045` 为判据证据产物，保留备查。
- **回归豁免（既有，非 U12 引入）**：`semantic-product-mounts`（ENOENT 外部 ontorepo，09 清单 §4 持续豁免）。（先前观察到的 quick-build 嵌入全局名断言失败已由泳道 G 提交 972b167e 修复，最终回归仅剩上述豁免项。）
- fixture 模型为 canned 应答：引导文案与工具选择按关键词确定性路由（证据可复现），「对话质量」以真模型条目另配后的负责人阶段测试为准（09 清单 §1 测试资产）。

## 处置补记（2026-12-10，阶段三 UI 走查 10 号 S2 解除；台账 v1.211/记录 168）

**R1「GUIDE 双轨发布门禁不可达」已按本节药方解除**：
- 平台补全（V321 双轨欠账，skill-registry）：新增 `GuideExecutionAdapter`（kind=GUIDE 执行单元：invoke 把契约正文投影为 `{"text","guide"}`，带 outputMaxBytes/outputSchema/inputSchema 防御缺省）；`SkillCatalog.guideContract` 存侧补派生四章——`type:"GUIDE"`（分发索引键）、只读 execution 四布尔（引擎按只读执行，受控调试单轮 WAIT_AND_RECHECK、对话内调用不进审批）、inputSchema/outputSchema（执行链参数与输出校验）、guard（roles=[BUILDER]+region 空，ADMIN 由 requireRole 通配覆盖）。单测 `GuideExecutionAdapterTest` 3/3。
- 种子编排扩展（`seed-build-assistant.mjs`）：GUIDE 走与 TOOL 同链双证据门禁（受控调试连接测试→选型验收→发布），验收问题随 GUIDE 定义内置（fixture 增 4 条指南选型路由，`dev-fixture-model.mjs`）；旧草稿按四章漂移自动升版重存（幂等）。种子另修正应用发布判定（`app.status==='PUBLISHED'` 判据——仅工具清单比对会把候选版本误判为已发布，正是本库走查实测 S2 的成因之一）。
- 实测（走查库 agent_platform_u01_e2e）：**GUIDE×4 全部 PUBLISHED；应用 ap-build-assistant PUBLISHED（cv=4）；8 工具 PUBLISHED**。快照见 `docs/evidence/2026-12-10-阶段三UI走查-处置/S2-处置后资产状态快照.txt`。
- **本 README 前表 GUIDE 各行「DRAFT（遗留 R1）」与 R1 条目自此作废，以本补记为准**；R4 口径（dev-hmac 回复在 run.output.text）在走查处置 smoke 中再次实证。
