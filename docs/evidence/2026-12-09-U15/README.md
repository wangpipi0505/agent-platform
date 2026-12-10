# U15 证据索引（运行监控·审计·统计打磨）

- 基线：分支 `feat/u-batch-20261209`，开工实测 commit `71be5399`（台账 v1.187 线；工作树含并行泳道未提交变更，本卡只动 §所有权清单内文件）。
- 走查栈：15173 控制台 / 15174 webapp / 1808x 后端（**旧构建 jar，禁止重启**）/ 25432 PG（agent_platform_u01_e2e）/ 28410 fixture。
- 取证环境说明（重要）：走查栈的 app/engine/skill/model 五进程为**旧构建**，不含本卡后端增量。取证采用**第二 monitor 实例**（`.local/u15-monitor.ps1`，端口 18086，从编译类启动，**保留清理调度禁用**，不触碰任何在运行进程），并将**本卡自行拉起的网关**（原网关进程已死，取证前不存在）的 monitor 路由指向 18086——因此浏览器经 15173 可达 `/admin/statistics/portrait` 与 `/admin/operations/trend` 新端点。engine/skill/model 的新端点在旧构建上游不存在，趋势卡/技能 TopN/模型用量在浏览器中呈**来源级降级**（如实显示原因，不伪造数据），符合卡面"缺则前端如实降级"与 AGENTS.md"不静默用假数据代替真实数据"。

## 逐判据表

| 编号 | 判据 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- | --- |
| U15-01 | 运行中心 24h 双序列折线+待处理告警卡；既有告警表能力不回退 | ①浏览器：登录 15173 → `#/operations`（headless playwright 脚本 `.local/u15-browser.mjs`）②`node .local/u15-browser.mjs` | `U15-01/operations-1-top.png`、`U15-01/operations-2-alerts-scrolled.png`、`browser-walk-result.json`（ops 段） | ①趋势卡渲染 24 小时标题+降级提示（旧引擎无 `/internal/operations/trend`，如实显示"运行趋势来源暂不可用"；折线渲染链路由 vitest 装配用例+补零纯函数用例覆盖）；②**待处理告警卡**出数（当前 0 条 → "暂无待处理"，直达处置按钮滚动到告警表）；③服务健康 5 卡变下钻链接（`#/services?q=<key>`）；④告警表/评估告警/确认按钮能力未回退（OperationsPage 既有区块未动）。**偏差**：卡面期望"fixture 造 ≥3h 流量"的实折线截图未能现场出数——受"禁止重启后端进程"约束（旧引擎无新端点），见顶部说明 |
| U15-02 | 审计三条件组合查询命中；详情抽屉 JSON 完整；导出 CSV 行数与筛选一致 | 同上脚本 `#/audit`：时间范围=最近24小时 → 事件类型=运行启动 → 查看详情 → 导出 CSV | `U15-02/audit-1-initial.png`、`audit-2-filtered-chips.png`、`audit-3-drawer-json.png`、`audit-export.csv`、`browser-walk-result.json`（audit 段） | 全部命中：500 条（全量）→ 24h+运行启动 → **63 条**；chips 双枚回显+清空全部；抽屉"审计详情 · 运行启动"含概要五字段+只读上下文 JSON（CodeViewer）；CSV 64 行=表头 1+数据 63 **与筛选一致**，含 BOM、中文事件列+原码列、RFC4180 引号转义 |
| U15-03 | 五组卡全部出数；抽 2 卡与源核对 | ①同上脚本 `#/statistics`（7d/30d 切换）②`curl` 见 `U15-04-api/portrait-admin.json` | `U15-03/statistics-1-portrait-7d.png`、`statistics-1b-portrait-lower.png`、`statistics-2-portrait-30d.png`、`U15-04-api/portrait-admin.json` | ①评测通过率趋势**实数出图**（12-08：10/20=50%、12-09：16/16=100%，与 portrait.evaluuations 同源——报告创建日序列）；②确认处理时效四类出表（存量待办+审计配对推导口径说明）；③运行量趋势卡=降级提示（同 U15-01 偏差）；④技能 TopN/模型用量=来源级降级（旧 skill/model 无新内部端点，页面如实给"刷新重试"）。**核对口径说明**：卡面"技能 Top1=技能统计页数字"的对账在新 skill 端点部署后成立——TopN 与技能统计页同源 `skill.execution_fact`（`SkillStatistics.top` 与 `query` 共用快照与粒度，代码注释已锚定）；"运行量=runs 计数"同理（trend 与 overview 同读 engine.run 权威）。**偏差**：走查栈旧上游导致这两卡现场无数字，属环境约束 |
| U15-04 | OPERATOR 统计只读（无导出/处置）；聚合端点 100 点上限与角色校验（USER 直调 403） | `cd docs/evidence/2026-12-09-U15/U15-04-api && bash`（命令逐条见 README-responses.md） | `U15-04-api/README-responses.md`、`portrait-operator.json`、`portrait-days31-clamped.json`、`portrait-admin.json` | 全部生效：trend `hours=49` → **400** `OPS_TREND_WINDOW_INVALID`；trend/portrait USER → **403**；portrait OPERATOR → **200**（只读，页面无任何写/导出按钮）；portrait `days=31` → 200 且响应 `days=30`（上限夹取）；点数预算=hours≤48+days≤30（engine 侧校验，守卫测试 `RunOperationsTest.trendGuardsRolesAndPointBudgetBeforeReadingTheDatabase`）；ADMIN trend 对旧引擎 → **502** 降级响应 |
| U15-05 | vitest+后端受影响模块对照基线零新增失败 | `cd web && npx vue-tsc --noEmit && npx vitest run`；`mvn -pl <模块> test` | `regression-frontend.txt`、`regression-backend.txt` | 前端：vue-tsc **0 错误**；vitest 全量 **750 例 749 过 1 失败**=既有豁免 `semantic-product-mounts > 菜单和既有工作台挂载生产组件`（开工基线同款，零新增失败；新增 11 例全过）。后端：engine **对照 HEAD 基线零新增失败**（HEAD：run=1125/fail=9/err=223/skip=440，全为缺 PG fixture 环境变量的既有环境性失败；含本卡：run=1126/fail=8/err=223——**严格劣于基线的项为零**，新增 `RunOperationsTest` 趋势守卫 1 例过）；admin-common 三类既有失败（`AuthorityPolicyTest`×2、`LocalRunAdvanceAuthorityTest`×2、`ServiceTokensDeploymentModeTest`×1）经 **stash 对照在 HEAD 同样失败**，非本卡引入；monitor/skill/model 见 `regression-backend.txt` |

## 附：F2-3 运行监控核对（卡面 §2.4，走查清单复跑）

| 能力 | 锚点（语义标识） | 状态 |
| --- | --- | --- |
| 失败行错误摘要 | `RunList.vue`「F2-3 失败行内联错误摘要」（errorSemantic/error 优先级链） | 在位未回退 |
| 诊断优先 | `RunDetail.vue`「F2-3 诊断优先」+ `anchorDiagnostics()`（失败运行默认落诊断锚点） | 在位未回退 |
| 面包屑 | `RunDetailPage.vue` `el-breadcrumb`（运行中心→运行详情） | 在位未回退 |
| TasksPage 列表规范 | `pages/TasksPage.vue` 消费 `DataPage` | 在位未回退 |

## 回归报告

- `regression-frontend.txt`：vue-tsc（0 错误）+ vitest 全量（750/749+1 豁免）原始输出。
- `regression-backend.txt`：admin-common 既有失败 HEAD 对照 + engine HEAD 基线对照 + monitor/skill/model 模块汇总。

## 遗留与豁免声明

1. **豁免（既有）**：`semantic-product-mounts` 1 例失败为开工前既有（stash 对照同在），本批判据口径沿用。
2. **环境性偏差（非裁剪）**：趋势折线/技能 TopN/模型用量三处的"现场实数出图"依赖新后端部署；在"禁止重启走查栈进程"约束下以降级态+守卫测试+端点响应记录取证。新后端部署后无需改代码即可出数（前端已按契约消费）。
3. **服务健康下钻**：健康卡 → `/services?q=<key>`（服务管理页当前不读 q 参数预置搜索——该页不在本卡所有权内，预置搜索留给 U14/后续卡；下钻动作本身已落地）。
4. **并行泳道提示**：verify-routes 当前 `MISSING 1 = gateway POST /auth/login`（来自已提交的 U18 `8d3407b1`，非本卡变更；本卡登记的 5 行目录通过校验）。
5. 统计页保留"历史统计查询与快照"折叠区（ADMIN），既有能力不回退。
