# M5 平台 A10 本机回归对照

2026-12-15 执行 12 号台账 20。对照起点为 U 批已验收提交 `6f787bbc`，通过 Git 源码归档构建独立基线。首次候选 `5ac90584` 含 M3、M4 及版本记录的离线导出。修订候选 `75c25369` 限定诊断工作台为来源受权的深链。回执候选 `144b77cb211cc7dd6eff8bbc7401ba68030edd9a` 增加原生诊断开关，平台前端与 `75c25369` 对应同一 Git 树。Java 平台对照使用 `5ac90584` 的源码，`144b77cb` 的平台 Java、配置及测试增量为该开关专项，单独在同一平台版本上复验。事项 22 的平台接入工作区改动未进入候选。

真实平台服务运行在本机 WSL 私有回环命名空间，分别使用全新的 PostgreSQL 16.16、Redis 和 MinIO，模型由本机 OpenAI 兼容协议桩提供确定性结果。真实浏览器用 Windows Chrome 158。正式诊断两主体走独立 Authority RS256 签发、网关及应用管理授权投影，再访问 Monitor。八条旧 API E2E 使用原脚本既有的本机受控 HS256 登录方式。运行日志和原始回执保存于本机 `.local/m5/a10/` 各分组目录。

## 前端与诊断切换

| 检查 | 基线 | 候选 |
| --- | --- | --- |
| 首次完整 Vitest | 811 项，808 通过，3 失败 | `5ac90584` 共 815 项，809 通过，6 失败。增加的三条失败来自离线诊断加入全局菜单、目录读条件及角色投影 |
| 修订后完整 Vitest | 811 项，808 通过，3 失败，0 跳过 | `75c25369` 共 816 项，813 通过，3 失败，0 跳过。三条失败与基线测试名相同 |
| 类型检查与路由目录 | Vue 类型检查通过。362 个 handler，服务票据目录 MISSING 0 | Vue 类型检查通过。372 个 handler，服务票据目录 MISSING 0 |
| 诊断深链 | 原角色矩阵与 20 个全局菜单保留作对照 | 离线诊断走 `#/diagnostics`。未登录被导航拒绝，普通平台登录后仍以 Monitor 来源 ACL 判断是否读取及写入。正常来源主体导入、签发、下载和独立验签通过。同租户未登记主体读详情、归因、结论均 403，业务出站连接为 0 |
| 原生诊断开关 | 原业务状态结构作对照 | `AGENT_DIAGNOSTICS_PLATFORM_PROJECTION_ENABLED` 默认开启。同一失败运行在开启和关闭时均经实际 HTTP 返回 200，诊断报告和归因随开关切换。原始错误、业务状态、只读 SQL、每次两次授权校验均相同，模型和工具出站均为 0。跨租户仍 404，专项 3 项通过 |

前端原有失败为 `chat-session-restore.test.ts` 的两条会话恢复状态断言和 `semantic-product-mounts.test.ts` 的外部挂载夹具缺失。两份全量报告保留原始错误。诊断工作台复验使用修订后的前端，实际下载包 2101 字节，归档摘要为 `sha256:cb1ffa6c6e99507c6fbcd770881af58ce8a91b997f35f36cc131498390003771`。平台公钥验签、两项文件摘要和原始报告关联全部通过。[M4 首轮浏览器证据](m4-diagnostic-workbench-browser-20261215.md)

## 平台业务与环境对照

| 范围 | 实测 |
| --- | --- |
| 网关 Windows HTTP/SSE | 两侧分别执行 `GatewayPublishedRunProxyTest` 33 项、`PortalRunEventsSseLifecycleTest` 38 项，共各 71 项通过。原 Windows 子进程保持真实网络及 TLS 测试环境。 |
| 本机 IAM、门户降级与兜底 | 双侧实际 PostgreSQL 环境下，`GatewayIamPortalHttpTest` 分别通过 36 和 37 项，`PortalSessionDegradeTest` 4 项、`LocalAuthenticationTest` 2 项均全过。Windows 子进程依赖的 SSE 和发布代理以独立 Windows 回执计。 |
| 运行时 PG 对照 | `6f787bbc` 的原始流式夹具等待阻塞超过进程预算，保留线程转储并停止该试验进程。复跑只覆盖 `592a3ecb` 的两份纯测试夹具，其余源码仍为 `6f787bbc`。引擎复跑 155 项，其中 152 通过、1 项缺应用服务夹具 classpath、2 项跳过。候选原组 158 项，156 通过、2 跳过。两侧的租约、发布受理边界、幂等、审批调度、流式和已选 Trace 用例均有真实 PG 回执。 |
| 平台发布事务与跨服务受理 | 应用发布事务两侧各 19 项通过。补齐原应用服务子 JVM classpath 后，`PublishedAdmissionHttpPostgresTest` 两侧均实际启动应用服务、引擎 HTTP 和两个全新隔离 PG，基线 19 通过、1 失败，候选 20 全过，无跳过。基线的 `unsupportedGraphAndEveryDependencyAreRejectedBeforeLegacyPreparation` 等待夹具子进程回复超时。两侧临时测试入口均只调整 Linux 的子 JVM 文件名及 classpath 分隔符，业务源码和原断言保持相同。 |
| 构建向导和主题 PG | 启用原 CR05/CR08 测试各自固定库配置，独立从空库迁移。向导会话、草稿装配和主题修订分别完成 4、1、2 项，两侧合计各 7 项通过。 |
| 发布门禁和授权评测 PG | 发布门禁 3 项、页面矩阵 4 项两侧均通过。使用专用 R37 评测库复跑运行时评测 3 项，两侧均通过。覆盖同一冻结候选的服务代调用只执行一次，以及两种入口沿用经授权的上轮答案。初轮评测连接被测试自身的专用库命名约束拒绝，最终使用 `agent_platform_r37_eval_m5`，业务和断言保持相同。 |
| 技能与产物 | 原组两侧各 101 项。基线 95 通过、5 失败、1 异常，候选 97 通过、3 失败、1 异常。候选四个非通过方法均在基线出现，包含同一晚到终态、回执查询与两项产物夹具。晚到终态单方法复跑两侧同报独立测试缺少可信签发装配，结果仍保留。 |
| 真实平台 API E2E | 两侧跑相同的 S1–S8 八场景，均通过 S3 记忆、S4 插件、S5 MCP 档案、S6 确认中心，合计各 208 条断言中 188 通过、20 失败。以下逐条核对旧失败。 |
| 模型连通、调用和用量 | 两侧真实模型网关完成本机协议桩的供应商连通和条目注册。专用 PostgreSQL 与各自临时密钥目录上的调用 38 项和用量统计 6 项合计各 43 通过、1 异常、0 跳过。两侧同一 `streamingToolCallsAreNotLostByChunkAggregation` 读取 SSE 工具调用缺项时报空指针。普通流式内容、非流式工具调用、用量统计与密钥轮换通过。 |

## U 批逐卡回执

卡片判据沿用 2026-12-10 全批签认单。下表区分本机本轮实测与需要继续使用原始签认材料的场景。范围不同或需要独有数据的项目保留其历史签认。

| 卡 | 本轮执行的本机用例 | 原场景或独有证据 |
| --- | --- | --- |
| U01 评测判分 | `evaluation-observer`、`evaluation-panel-review-fixes`、`EvaluationSemanticDigestTest` 两侧通过。真实 R37 PostgreSQL `EvaluationRunPostgresTest` 各 3 项通过。 | 三个已验评测数据集与慢模型场景、『评测列表 N+1』原录制回执。 |
| U02 调用索引 | 两侧各装载 200 个运行和 12,000 条工具调用。V243 连续两次执行，均从顺序扫描切换到 `idx_tool_call_run`，返回相同 60 行。两侧 live Flyway 加载 V243，TraceStore 定向用例实际运行。 | 本机执行计划位于两侧 `u02.log`。[U02 准则](../2026-12-09-U02/README.md) |
| U03 管理 API | 两侧实际执行路由目录核查，MISSING 均为 0。旧 E2E 经本机网关运行，评测、权限和状态的相关前端用例复跑。 | 原 44 路径活文档采集与类型再生成的字节对照。[U03 历史差异](../2026-12-09-U03/差异清单.md) |
| U04 快速构建 | 两侧 `quick-build`、`quick-build-wizard`、`openapi-import` 等用例通过，向导会话和草稿装配实际 PG 各侧 5 项通过。参数化实际 OpenAPI 导入入口另有本机浏览器证据。 | 八步整链、步数裁定及原发布走查。[参数化入口验收](quality-browser-walkthrough-20261215.md) |
| U05 工作区编排 | `u05-config-contract`、`u05-debug-chat`、`draft-trial-rendering` 双侧通过。真实浏览器加载并编辑冻结来源外的独立 FLOW 草稿。 | 原能力卡片墙和会话工具选择的逐屏复走。 |
| U06 画布 | 真 Chrome 双侧加载十类节点库，同一合法三节点草稿，下拉新增 CODE 六次均得到 9 节点、零重叠。摆放参数化 Vitest 全过。 | 原拖放压节点轨迹与各类型色板字形实拍。 |
| U07 表单向导 | SchemaForm 关联用例、`wizard-draft`、`skill-precheck` 与 JSON 源码约定由全 Vitest 复跑。向导会话在两侧 PostgreSQL 复验。 | 五处表单逐屏走查、浏览器草稿回填与弹层限高的原输入。 |
| U08 列表治理 | `resource-workbench`、`use-live-list`、`use-data-page-columns` 双侧通过。实际浏览器打开应用、任务与运行相关页面。 | 原筛选枚举、chips、分页档、骨架屏的完整 D1–D5 走查。 |
| U09 滚动布局 | 真 Chrome 双侧在 1440×900、1280×800 各打开九条实际路由。18 组检查均无 document 滚动条沟槽及横向溢出，画布实机可连续新增。 | 原运行详情最长页、向导实际限高和嵌入端的专项像素测量。 |
| U10 提示词模板 | `prompt-template-creation`、`publish-gate`、发布事务和冻结摘要用例双侧通过。R55/R56 的发布门禁和页面矩阵两侧共各 7 项通过。 | 原编辑、试渲染、发布及冻结语义三轮浏览器证据。 |
| U11 组件视觉 | 全 Vitest 覆盖错误边界、主题和呈现。实际诊断工作台的成功、拒绝和下载可见，版本页 404 使用同一错误横幅。 | 原剩余域视觉逐项销号、吸顶与评测图表全三段走查。 |
| U12 构建助手 | `build-assistant`、`assistant-turn-state`、`assistant-visual` 及原有确认接口双侧复测。真实旧 E2E S6 17/17。 | 原 GUIDE/只读/功能各四条、对话面板及自批拒绝全过程。原签认保留的 R2/R3 后续项另有归口。 |
| U13 助手主题化 | `u13-assistant-theme` 21 条及助手品牌契约双侧通过，主题修订真实 PostgreSQL 每侧 2 项通过。 | 原九项契约的像素 diff、素材样例和 #e1e4e8 对比度现场。 |
| U14 角色与数据 | 固定菜单矩阵全部通过。真实旧 E2E S8 的原用例双侧比较，登录、跨主体和作用域拒绝另有正式浏览器及 IAM 接口回执。 | 五身份完整现场读门及部署态审计链。 |
| U15 运行、审计和统计 | `u15-audit-statistics` 及统计生命周期用例双侧通过。实际浏览器访问运行、审计、统计和确认页面。 | 原 500 行 CSV、趋势图逐步区间、五组卡和四项权限上限现场。 |
| U16 中文显示 | `dict`、`reason-code-text` 双侧通过。前端跨模块挂载单项仍发生基线同名的本体视图夹具缺失。 | 原 240 项中文口径和逐屏视觉判据。 |
| U17 用量和速度 | `u17-usage` 4 项、`session-token-meter` 双侧通过。两侧真实模型网关连测确定性桩，PG 用量统计各 6 项通过。 | 最初的四要素原始逐项来源数据、真实供应商及嵌入宿主联调。 |
| U18 门户兜底 | 无门户桥接进入本机登录，双侧错口令实际 401，正确口令实际 200 并显示工作台。Gateway IAM、降级与正式来源权限另有 HTTP 复验。 | 生产目录与部署态联调由原跟踪项承接。 |

## 八条旧 API E2E 的失败明细

基线和候选失败键按场景与断言名称逐项一致。应用于同一本机脚本的运行环境改动仅将硬编码 Windows psql 路径指向隔离环境原生 `/usr/bin/psql`。业务断言保持原样。

| 场景 | 同时出现的失败断言 |
| --- | --- |
| S1 | 受理态应为 ACCEPTED，实际均已进入 QUEUED |
| S1 | 取消立即到达 CANCELLED，实际为 QUEUED 或 RUNNING |
| S1 | 重复取消回读原 CANCELLED，实际为 QUEUED 或 RUNNING |
| S1 | 恢复检查仍为 CANCELLED，实际仍 RUNNING |
| S2 | 旧剧本预期步骤锚点 404，当前派发后已出现且返回 200 |
| S2 | 步骤锚点旧错误码 TASK_STEP_NOT_FOUND，实际 OK |
| S7 | 白名单 detail 应 200，实际 401 |
| S7 | 白名单 events 应 200，实际 401 |
| S7 | 白名单 result 应 200，实际 401 |
| S7 | 白名单外 cancel 应 403，实际 401 |
| S7 | 白名单外错误码应 APP_BINDING_DENIED，实际 INTEGRATION_TICKET_EXPIRED |
| S7 | 白名单外 resume 应 APP_BINDING_DENIED，实际 INTEGRATION_TICKET_EXPIRED |
| S7 | SERVICE 面 PLAN 应 403，实际 401 |
| S7 | SERVICE 面 AGENT-only 错误码应 SERVICE_AGENT_ONLY，实际 INTEGRATION_TICKET_EXPIRED |
| S7 | 白名单外预期存在 INTEGRATION_PATH_FORBIDDEN 审计，实际未出具 |
| S7 | 跨应用入口预期 403，实际 401 |
| S7 | 跨应用错误码预期 APP_BINDING_DENIED，实际 INTEGRATION_TICKET_EXPIRED |
| S7 | 撤销后带 Origin 预期 401，实际 403 |
| S7 | 撤销错误码预期 INTEGRATION_TICKET_EXPIRED，实际缺少 JSON 错误信封 |
| S8 | 本人取消应立即到达 CANCELLED，基线 FAILED，候选 QUEUED |

## 执行入口和回执

所有相对回执路径均以本机 `.local/m5/a10/` 为根。

| 执行范围 | 入口与回执 |
| --- | --- |
| 前端 | 归档源码使用 `npm --prefix web run test` 的 Vitest 入口及 `vue-tsc --noEmit`。最终报告为 `base-web/vitest-final.json`、`fixed-web/vitest.json` 及各自 `vue-tsc.log`。路由目录通过 `node scripts/verify-routes.mjs` 对照，两侧 `routes.log`。 |
| PG、Redis、MinIO 和 JVM | `run-backend.sh` 执行最初各平台组，`extra-tests.sh` 和 `admission-rerun.sh` 执行补跑组。每次使用独立本地命名空间和测试库。两侧 `reports/` 下保留 Surefire XML，用例组日志分别为 `core.log`、`runtime-rerun.log`、`skills.log`、`app-pg-rerun.log`、`eval-gate-rerun.log`、`model-core-rerun.log`、`admission-preparation.log`、`admission-rerun.log` 和 `gateway-win/maven.log`。 |
| 真实 API E2E | `run-live.sh` 启动真服务，执行 `node scripts/e2e/run-all.mjs`。两侧保留 `live/m5-3-e2e-report.json` 与 `live/e2e.log`，原始 JSON 的 SHA-256 分别为 `73710087542f5af6b57703af32b108511b311dd43ca153b0e0957c5ba8d40355` 和 `1018a0832d3e5915a074f92f3c4c7137cddd95bf8df848d1e879a11011b9d002`。 |
| 真实浏览器及开关 | 双侧 Chrome 回执为 `browser/result.json`，两份归一结果的 SHA-256 均为 `1ca46aef4136e4cebd48a2fb14f36eeaca3d4dfaaa4e20248241f87bab8a626f`。正式深链两主体在 `diagnostic/verified` 和 `diagnostic/denied`。原生开关回执在 `diagnostic-toggle.log`。[离线版本页正式 IAM 浏览器回执](m5-version-bundle-browser-20261215.md) |

本轮实测覆盖详见上表和逐卡回执。18 卡原有的独有数据、逐屏录制和部署现场仍按全批签认单追溯。本机新测与原回执的适用范围以各卡为准。
