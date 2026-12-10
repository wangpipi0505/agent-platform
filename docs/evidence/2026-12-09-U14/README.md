# U14 证据索引

- 卡号：U14 五角色页面与数据权限核对（泳道 N，核验为主+一处守卫级修复）
- 基线：分支 `feat/u-batch-20261209`｜HEAD `3975a451`（origin 对齐；工作树为多泳道共享，U15/U09 在途未提交文件归属见回归表）
- 实测：2026-12-10 @ 走查栈 15173（控制台，VITE_AUTH_MODE=dev）+ 18080（六服务，AGENT_SECURITY_MODE=dev-hmac，DB `agent_platform_u01_e2e` @ PG 25432）+ webapp 15174
- 主体：本地 HS256 出票五角色（配方=`scripts/seed-build-assistant.mjs` mint() 同构；`u14-admin/builder/approver/operator/user/user2`，票据 claims 清点 `probes/tokens-subjects.json`）
- 只读纪律：全部 GET 只读；POST 仅两类——空/非法载荷鉴权探针（无资产产生）与测试资产 ap-build-assistant 上的探索性会话创建×2/越权轮次×1（意图逐条注明于对应 JSON）；未写/删库、未重启服务

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U14-01 矩阵定稿交付 | 核对源=总纲 §4+各卡 §3；实现锚点=V131 活表+page-access.ts+探针 | `U14-01-角色矩阵定稿表.md` | 定稿表覆盖全部新增功能入口；9 行零冲突，4 项口径偏差编号登记（G-1/G-2 移交 U15 在途域、G-3 待裁定、G-5 既定项），G-8 本卡修复 |
| U14-02 入口可见性双口径 | 服务端：`psql` 查 `app.capability_page`（V131 存量 28 行）；控制台：`node .local/u14-snapshots.mjs`（五角色票据经 /auth/dev-token 拦截换入 15173 实渲染，1440 宽无头） | `probes/v131-live-rows.txt`、`snapshots/menu-summary.json`、`snapshots/menu-*.png`、`snapshots/deeplink-*.png` | 可达页 28/15/0/10/0、菜单页 20/8/0/7/0 五角色全吻合；深链越权→/not-found?denied=<页名>；F12 复核 `git diff 6e711e23..HEAD -- page-access.ts` 为空=零新路由 |
| U14-03 越权 API 二次校验 | `node .local/u14-evidence.mjs`（写探针=空/非法载荷） | `probes/write-probes.json`、`probes/read-matrix.json`、`probes/guard-probes.json`、`probes/audit-log-confirmation-denied.txt` | 三例全部 403 有效（USER 写、OPERATOR 深链/菜单、BUILDER 工作区外按 G-4 口径分层）；审计分层留证：确认中心越权 403 落日志审计行（活捉 5 行），`platform_access_denial` DB 表=iam 模式行为（G-6 登记，活表 0 行） |
| U14-04 APPROVER 现状留证 | 五角色出票探针+授权页/服务端锚点 | `probes/approver-config.json`、`probes/guard-probes.json`、`snapshots/menu-approver.png`、定稿表 §6 | authority 未扩展（角色集 4 值无 APPROVER）：approve 主体 0 菜单+深链 403；就绪面留证（page-access write=approve、ApprovalsPage 只读 UI、服务端 ENTRY_ROLES 已收 APPROVER counts=200）→「待扩展后自动生效，无需改前端」成立 |
| U14-05 数据边界抽查 | `node .local/u14-evidence.mjs`（会话互查/任务范围段） | `probes/boundary-user-sessions.json`、`probes/boundary-user-cross.json`、`probes/boundary-tasks.json`、`probes/boundary-tasks-totals.txt` | USER 双账号互查：列表仅本人+跨读 404；OPERATOR/USER 任务=本人口径（total=0 vs ADMIN=8）、principalId 自报 403 TASK_SCOPE_FORBIDDEN；BUILDER 工作区外=dev-hmac 读面开放（G-4 模式口径登记） |
| U14-06 回归零新增失败 | 见 `U14-06-regression.txt`（三条命令+冻结基线对照） | `U14-06-regression.txt` | skill-registry：新增单测 3/3 过；全量 871 例 3F+26E 与冻结基线（HEAD 归档树）逐类同数=零新增；前端 vitest 750 例 2 失败均为既有豁免/U15 在途未跟踪文件，vue-tsc 唯一错误同源——**U14 归因失败=0** |

## 修复清单（守卫级，1 项）

| 文件 | 变更 | 回归 |
| --- | --- | --- |
| `skill-registry/.../application/ServiceLifecycle.java` | 新增 `canReadServices()`（Roles.hasAny(ADMIN,OPERATOR)，随 OperationsService.trend/PortraitService U15 先例口径）+`adminOrOperator()`；`list()/get()` 读面放行 OPERATOR（G-8：V131 `/services`=ADMIN+OPERATOR 而原 admin() 拒）；10 处写面 admin() 不动 | `ServiceLifecycleReadGateTest` 3 例过；模块全量零新增（对照冻结基线） |
| `skill-registry/.../application/ServiceLifecycleReadGateTest.java` | 新增（放行/拒绝/真实拒绝路径错误形状） | 同上 |

## 回归报告

`U14-06-regression.txt`

## 遗留与豁免声明

1. **R1（运行时复验受限）**：走查栈六服务按红线未重启，G-8 修复的运行时效果以模块测试+冻结基线对照背书；栈下次重启后 OPERATOR 打开 /services 即为修复后行为。
2. **R2（G-1/G-2 移交 U15）**：统计读族+运行中心读族 OPERATOR 放行归 U15 域（其工作树在途改动含同名文件，U14 未触碰）；其新增 portrait/trend 端点已按 ADMIN+OPERATOR 口径实现。
3. **R3（G-3 待裁定）**：U10「OPERATOR 只读」格 vs V131 页矩阵冲突，不自行放宽（卡面 §5「不动 V131 存量 28 条」），需核对侧/负责人定夺。
4. **R4（模式口径）**：走查栈=dev-hmac（服务角色门+前端页矩阵门有效；授权范围/DB 审计链=iam 模式行为）；本卡所有「应拒未拒」类读面 200 均按此口径登记，iam 部署验收时按 §3 G-4 锚点复验。
5. **R5（多泳道共享工作树）**：vitest/vue-tsc 的 U15 在途失败与 U09/U15 未提交文件已在回归表逐条注明归属；U14 提交仅含本卡文件（service 两文件+本证据目录）。
