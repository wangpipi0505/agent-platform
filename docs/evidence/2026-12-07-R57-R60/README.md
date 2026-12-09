# 1109 四项整改逐条验收记录

2026-12-07 · 台账 v1.182 · 源码基线 `origin/upgrade/20261103@c4eab377` · E2 隔离项目 `1109-r57-r60-20261207`。

R-57 已通过，R-58～R-60 进行中。当前 **20/29** 按 09 §12 整项通过，8 项部分取证，1 项失败。按次保存二进制和前端摘要。[B](e2-candidate-b-artifacts.json) · [C](e2-candidate-c-artifacts.json) · [D](e2-candidate-d-artifacts.json) · [E](e2-candidate-e-artifacts.json) · [F](e2-candidate-f-artifacts.json) · [G](e2-candidate-g-artifacts.json) · [H](e2-candidate-h-artifacts.json) · [I](e2-candidate-i-artifacts.json) · [J](e2-candidate-j-artifacts.json) · [K](e2-candidate-k-artifacts.json) · [L](e2-candidate-l-artifacts.json)

## 基线

- 前端 `npm.cmd test -- --maxWorkers=2 tests/graph.test.ts tests/workspace-shell.test.ts tests/publish-gate.test.ts tests/plan-detail.test.ts`，35/35。[日志](baseline-web.txt)
- 后端在 JDK 21 和独立 PostgreSQL 上执行 `mvn.cmd -B -ntp -pl engine-runtime -am -Dtest=PlansApiTest,RunServiceContextPackTest,IntegrationTaskReadPostgresTest,FlowDebugControlPostgresTest,FlowNodesPostgresTest -Dsurefire.failIfNoSpecifiedTests=false test`。实际发现并执行前 3 个测试类，21/21，零跳过。[日志](baseline-engine-postgres.txt)
- 专用候选内身份、数据和服务已启动。前端上传前后 SHA-256 一致。[主栈只读检查](e2-main-readonly-baseline.txt) · [前端摘要](e2-frontend-sha256.json)

## 逐项记录

| 卡 | 用例 | 正式判定 | 候选及证据 |
| --- | --- | --- | --- |
| R-57 | PLG-01 四类真实来源 | 通过 | E2 四类实际来源经候选网关成功，精确版本、摘要、能力、DISCOVERED 及工作区主体读回均核对。 [R-57 E2](../2026-12-07-R-57/e2-acceptance.md) |
| R-57 | PLG-02 重扫与冲突 | 通过 | E2 同源重扫、增加／变更／移除、同版本异摘要整批失败及旧目录回读已执行。 [R-57](../2026-12-07-R-57/README.md) |
| R-57 | PLG-03 竞态与失败 | 通过 | E2 非法清单、HTTPS 503、并发重放、迟到结果与停用已通过，数据库确认旧认领代次 1→2 后拒绝旧写。 [R-57 E2](../2026-12-07-R-57/e2-acceptance.md) |
| R-57 | PLG-04 启用及出站 | 通过 | 未确认差异先启用被拒。授权真实技能调用成功，第 2 次已发请求在撤权后按固定版本结算。撤权、停用版本及停用来源的新请求均 422，新增出站为零。 [R-57 E2](../2026-12-07-R-57/e2-acceptance.md) |
| R-57 | PLG-05 权限和技能目录 | 通过 | 真实工作区角色、跨租户和审计已核。TOOL／GUIDE 筛选与统计通过，B 返回非空固定应用版本引用，隔离范围按当前角色生效。 [R-57 E2](../2026-12-07-R-57/e2-acceptance.md) |
| R-58 | MCP-01 建档与握手 | 通过 | SSE 2024-11-05、Streamable HTTP 2025-06-18 及协商 2025-03-26 均实测，C 两个正式批准档案版本均能解析，协议错误未回切。 [R-58 E2](../2026-12-07-R-58/README.md) |
| R-58 | MCP-02 目录 | 通过 | 两类受控真服务均实际完成两页发现，输出 Schema 和差异已核，档案绑定下生成精确审核草稿，黑盒失败保留目录。 [R-58 E2](../2026-12-07-R-58/README.md) |
| R-58 | MCP-03 真实调用 | 失败 | C 已完成双档案发现、审核与技能 grant；真 IAM 调试的异步引擎仍无耐久执行授权，正式运行缺 MCP 分派。 [R-58 E2](../2026-12-07-R-58/README.md) |
| R-58 | MCP-04 失败分类 | 部分取证 | E2 已取得凭据、超时、不可达及协议分类、失败批次和旧目录。未知结果对账待验。 [R-58](../2026-12-07-R-58/README.md) |
| R-58 | MCP-05 批次与修订 | 通过 | 同请求 RUNNING 回执、乱序、旧批次、停用和在途修订已复验。旧 rev=2 返回 `discarded:true`，新 rev=3 未写测试结果。 [R-58 E2](../2026-12-07-R-58/README.md) |
| R-58 | MCP-06 版本及兼容 | 部分取证 | C 已验证变更重审、工作区读与撤权、无档案旧 SSE 草稿的真实两页发现。旧发布固定及 Schema 漂移零调用待正式运行链。 [R-58 E2](../2026-12-07-R-58/README.md) |
| R-59 | PLN-01 修订和权限 | 通过 | E2 读取固定修订、步骤、依赖及待补项。从浏览器选择可编辑目标、实际导入、刷新仍显示修订 2 和六个节点，源摘要精确一致。无源读取、无目标编辑及跨租户均拒绝，源计划只读且未改动。 [源与草稿](e2-plan-r59-c03.json) · [浏览器](flow-e2-g09-browser.json) · [撤权](e2-plan-r59-e02-grants.json) · [旧发布和来源](e2-plan-r59-f03-old-release.json) |
| R-59 | PLN-02 转换和草稿 | 通过 | 实际模型、条件和固定技能转换图落库，修订一次，摘要映射读回。另以已有发布目标导入复验，原发布版本和源计划修订回读一致。[图](e2-plan-r59-c03.json) · [旧发布](e2-plan-r59-f03-old-release.json) |
| R-59 | PLN-03 不可转换 | 通过 | 不支持类型、缺输出契约和错误依赖均按步骤及字段定位，422 后草稿无写入。画布错误可键盘定位至节点属性。[类型及契约](e2-plan-r59-c02.json) · [依赖](e2-plan-r59-f03-old-release.json) · [画布定位](flow-e2-d1-browser.json) |
| R-59 | PLN-04 幂等和并发 | 通过 | 串并发及编辑后同参均返回原修订。异参、旧基线、坏摘要分别按契约 409。实际移除源或目标权限后均拒绝，同一目标未再写，撤权场景在隔离数据库注入并恢复。[回执](e2-plan-r59-c03.json) · [撤权](e2-plan-r59-e02-grants.json) |
| R-59 | PLN-05 调试后发布 | 部分取证 | 纯 FLOW 同一修订经 IAM 单步、全量、评测及授权发布，外部结果已核。对实际导入的混合图分别启动单步和全量均失败 `403 APP_PUBLISHED_HTTP_403`，草稿保持原修订。待联验异常分支、修正后再发布。 [纯图调试](e2-draft-debug-f01.json) · [评测](e2-evaluation-r59-f04.json) · [发布](e2-release-r59-f05.json) · [混合图](e2-r59-mixed-live-gate-k01.json) |
| R-59 | PLN-06 外部执行 | 通过 | 真实短票任务、固定 `flowRef`、节点、内联结果、下载及摘要同源。SERVICE `PLAN`／`FLOW` 各 403，跨应用结果与附件各 403；切换后原任务和新发布准确，非法冻结图 409。普通 Agent 使用实际模型复跑成功。[固定 FLOW](../2026-12-07-R-60/e2-c-pln06-replay-and-ownership.json) · [普通 Agent](../2026-12-07-R-60/e2-c-complete-ordinary-agent.json) |
| R-59 | FLOW-QA-01 画布操作 | 通过 | K 真门户经三宽度和实际分支图复验，画布显示六节点及六边，保存可键盘到达且焦点可见。新增、节点拖动、鼠标连接桩连线、键盘连线、撤销重做、删除、错误定位与保留类型隐藏已验证。 [操作](flow-e2-k01-browser.json) · [拖动](flow-e2-g11-browser.json) · [键盘](flow-e2-i03-browser.json) · [三宽度](flow-e2-k02-branch-widths.json) · [1440](flow-e2-k02-branch-1440.png) · [1024](flow-e2-k02-branch-1024.png) · [768](flow-e2-k02-branch-768.png) |
| R-59 | FLOW-QA-02 分支及旧数据 | 部分取证 | 已验环路、断边和不可达节点定位，E2 老草稿仅移布局持久化且业务图完全一致。实际模型与技能混合样本在调试入口失败，两个不同业务输入的分支执行和字段隔离证据待齐。 [前端](frontend-regression.txt) · [老草稿](flow-e2-g11-browser.json) · [混合图](e2-r59-mixed-live-gate-k01.json) |
| R-59 | FLOW-QA-03 草稿恢复 | 通过 | E2 Chromium 拖动后可放弃、恢复及按键保存，刷新读回改动，旧草稿业务图相同，调试和发布显示同一保存修订。两位编辑者使用同一基线，先到者被保存，后到者 409 `DRAFT_CONFLICT`，刷新保持先到者。 [浏览器](flow-e2-g11-browser.json) · [并发](e2-flow-save-cas-i01.json) |
| R-59 | FLOW-QA-04 调试与异常 | 部分取证 | F 真 IAM 下单步两节点、过期暂停序号、重放、全量与取消实测，返回节点耗时和输出。模型、技能、超时、重试、真实与 Mock 的同链验证待做。[实测](e2-draft-debug-f01.json) |
| R-59 | FLOW-QA-05 预检与执行 | 通过 | L 对结构、缺参、坏映射及失效引用的四条真实浏览器请求均 409，分别显示检查组、环路或 `calc.expression`、`outputs[0].from`、`retired.skillRef`，可返回编排。修正至草稿 6 后同一候选调试、正式评测、批准发布 v1、激活、外部短票调用和 11 字节 SHA-256 均实测。 [四类浏览器检查](flow-e2-l05-precheck-browser.json) · [映射截图](flow-e2-l05-precheck-mapping.png) · [修正发布](e2-flow-precheck-repaired-l01.json) · [接入](e2-flow-precheck-repaired-config-l02.json) · [外部](e2-flow-precheck-repaired-external-l03.json) |
| R-59 | FLOW-QA-06 界面权限 | 部分取证 | 同一纯 FLOW 候选，BUILDER 经浏览器开始单步并跑完，可见发布预检，看不到批准；OPERATOR 看不到编辑或批准，接口拒绝调试和写入；ADMIN 实际批准并发布。缺独立的 BUILDER 送审事实和待审读回。 [同一候选浏览器](flow-e2-g13-same-candidate.json) · [单步截图](flow-e2-g13-builder-paused.png) · [只读截图](flow-e2-g13-reader.png) · [实际发布权限](e2-release-r59-f05.json) |
| R-60 | RUN-01 最小部署 | 通过 | E2 实际网关、IAM JWKS、已用 workload 凭据、模型端点与 Redis 配额、对象桶、启用插件和 MCP 目录就绪。必要依赖注入后就绪 200→503→200。 [最小栈](../2026-12-07-R-60/e2-minimal-trial.json) · [故障](../2026-12-07-R-60/e2-fault-injection.json) |
| R-60 | RUN-02 发布与环境 | 通过 | 零历史会话。缺摘要 400、发布不存在 404、绑定不符 409，新旧版本在显式与缺省环境均 200。 [诊断](../2026-12-07-R-60/e2-role-diagnostics.json) · [新旧发布](../2026-12-07-R-60/e2-release-history.json) |
| R-60 | RUN-03 装载事实 | 部分取证 | E2 九类依赖在固定发布可定位，真实技能调用与冻结摘要一致。需补同发布下的实际模型推理。 [依赖](../2026-12-07-R-60/e2-resource-facts.json) · [实际技能](../2026-12-07-R-60/e2-b-protected-pair.json) |
| R-60 | RUN-04 四项故障 | 通过 | E2 最小栈任务与会话均经历 422／422／422／503。相关任务、会话、运行及调用数不变，四次恢复分别复跑成功。 [四项注入](../2026-12-07-R-60/e2-fault-injection.json) |
| R-60 | RUN-05 权限 | 通过 | E2 ADMIN／BUILDER／OPERATOR 200，门户 USER `403 RESOURCE_MANIFEST_FORBIDDEN`，真实 SERVICE `403 SYS-AUTH-403`。另验跨应用 BUILDER 403、已知跨租户发布 404。 [诊断](../2026-12-07-R-60/e2-role-diagnostics.json) · [跨租户](../2026-12-07-R-60/e2-cross-tenant-denial.json) · [SERVICE](../2026-12-07-R-60/e2-minimum-integration-trial.json) |
| R-60 | RUN-06 部署对照 | 部分取证 | 同一固定 HTTP 技能 FLOW 在最小／完整的真实结果和下载 11 字节完全相同。另一固定 CHAT 发布在两种部署实际推理成功，业务结果一致且各自附件摘要正确，附件仅来源标识不同。尚未做到同一发布同时使用模型和技能。[技能](../2026-12-07-R-60/e2-b-protected-pair.json) · [模型](../2026-12-07-R-60/e2-c-ordinary-agent-download-comparison.json) |

## 剩余九项与复验条件

| 用例 | 当前卡点 | 补齐后的 E2 复验证据 |
| --- | --- | --- |
| MCP-03 | 受保护的技能调试缺耐久授权，正式运行缺 MCP 工具分派。 | SSE 和 Streamable HTTP 各提交发布版本调用一次，核对连接、修订、批次、Schema、工具名、参数和次数，并验证三种禁止情形零出站。 |
| MCP-04 | E2 尚无正式 MCP 工具已发送但结果未确定的调用事实。 | 捕获已发送、结果未知和对账记录，检查同调用与同请求回放都没有第二次远端调用。 |
| MCP-06 | E2 尚缺新旧发布的实际调用对照和运行时 Schema 漂移验证。 | 旧发布继续触发原冻结工具版本，新发布触发已重审版本，漂移时记录阻断与零 tools/call。 |
| PLN-05 | 模型和技能混合草稿在冻结候选依赖时返回 403。 | 同一导入候选逐步和全量运行，复核目标修订与来源摘要、异常修复、评测和批准发布。 |
| FLOW-QA-02 | 双分支可展示，混合图无法进入正式调试。 | 同一个模型、技能、HTTP 混合图用两组输入分别命中两条分支，核对上游映射、字段隔离、静态错误和结果。 |
| FLOW-QA-04 | 纯图已通过单步与全量，带外部依赖的可重试失败、超时和 Mock 待取证。 | 记录尝试次数、截止时间、错误分流和下游状态，实测在四次交互内定位失败、输入及输出或错误。 |
| FLOW-QA-06 | BUILDER 独立送审和待审读回缺失。 | BUILDER 从同一草稿提交申请，ADMIN 按现有角色从待办读取并批准，OPERATOR 界面和接口均拒写；关联快照、截图、发布与运行。 |
| RUN-03 | 九类装载事实可查，模型实际推理和实际技能目前由两个发布分别证明。 | 固定一个发布完成真实模型及技能调用，并逐项核对网关、引擎、依赖冻结值和执行事实。 |
| RUN-06 | 同一固定发布分别在最小与完整部署实测混合依赖仍缺。 | 在两套独立部署对同一发布输入同一业务数据，核对版本、两类真实远端调用、业务结果和同源下载摘要。 |

## R-59 同一候选证据链

按应用编码、草稿修订、预检候选 SHA-256、评测记录、发布摘要、外部任务 ID、运行 ID 和下载 SHA-256 串联。分别保存 1440、1024、768 宽度的关键页面截图，记录错误定位和角色操作，捕获脱敏请求、响应、实际节点顺序及产物字节摘要。正例与权限、故障负例使用各自已登记的同候选身份和样本。

## R-59 首轮 IAM 阻断及复验

已授权工作区 BUILDER 通过本地真网关提交草稿调试，收到 `403 SYS-AUTH-403`，运行行数 2→2。[原始响应](../2026-12-07-R-60/local-docker-builder-debug.json)

候选 F 修复纯图调试授权，H 同一候选正式外部短票任务 `task-bdca3a19c8a84bfabef1` 成功，实际下载 11 字节 SHA-256 `9d709bba0358da8fdf5600bb3692fa32d0aa2a19a08152cf4307e0b4240e71ac`。运行事实显示 START、END 均成功，应用版本 1 与原候选摘要一致。受保护的单个只读 HTTP 技能已验证实际执行，混合图节点授权仍缺。[IAM 调试](e2-draft-debug-f01.json) · [正式短票](e2-external-r59-h02.json) · [运行事实及主栈只读](e2-main-readonly-and-frozen-runtime-h02.txt)。

E2 首轮计划导入未启用 engine 服务票据解析。修订入口、方法、调用方、动作及目标草稿范围后，正式网关及浏览器导入成功。[首轮](e2-plan-r59-b01.json) · [候选 G](flow-e2-g09-browser.json)。
