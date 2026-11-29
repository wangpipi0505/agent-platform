# A 批逐项结果

候选 `54582cd1`。09 §3 共 63 项，本轮 通过 33、部分 17、未满足 13。场景中的 191 个断言另有逐项回执。

“部分”列出已实测的部分和余项。测试数据库、真实模型记录和本地机制回归均注明来源。

| 用例 | 操作 | 预期 | 本轮实测 | 判定 | 证据 |
| --- | --- | --- | --- | --- | --- |
| FT-SES-01 | 会话列表分页与过滤 | 按受理人过滤；`limit` 上限生效；顺序稳定 | 两个 USER 会话与一个 ADMIN 会话分开验证。本人顺序稳定，分页游标排他，limit=201 返回 400。 | 通过 | [formal-ft-session-retest.txt](formal-ft-session-retest.txt) |
| FT-SES-02 | 发送→流式帧 | 帧序稳定；`assistant/message` 帧 data 为合法 JSON；断线可续 | 真实 DeepSeek 对话有四种流式事件，首读和断开后续读的帧序号、JSON 数据与事件接口一致。 | 通过 | [formal-ft-session-retest.txt](formal-ft-session-retest.txt) |
| FT-SES-03 | 事件游标排他 | 只返回 seq>N；`nextAfterSeq`=最后扫描 seq（不 +1） | afterSeq 排除起点，返回的 nextAfterSeq 等于末条 seq。 | 通过 | [formal-ft-session-retest.txt](formal-ft-session-retest.txt) |
| FT-SES-04 | 诊断视图权限 | 仅 OPERATOR/ADMIN；USER/BUILDER 403 `SESSION_DIAGNOSTIC_VIEW_FORBIDDEN` | 四类门户身份的本人诊断均按预期。ADMIN、OPERATOR 为 200，USER、BUILDER 为 403 SESSION_DIAGNOSTIC_VIEW_FORBIDDEN。集成身份无法建立门户会话。 | 通过 | [role-matrix.txt](role-matrix.txt) |
| FT-SES-05 | 非 ASCII 逐字节 | 收到字节等于原文（UTF-8） | 逐帧严格按 UTF-8 解码，assistant/message 包含完整“你好，星空🌙”，十六进制末尾 f09f8c99 与输入一致。 | 通过 | [formal-ft-session-retest.txt](formal-ft-session-retest.txt) |
| FT-SES-06 | SSE 背压与连接上限 | 慢消费者断开并写审计；超限 429 `SESSION_SSE_CONNECTION_LIMIT` | E2 保持 50 个有效读流，第 51 个为 429 SESSION_SSE_CONNECTION_LIMIT，服务有审计。慢消费者断开与审计由同候选真实 PostgreSQL 专项覆盖，E2 未制造超限积压。 | 部分 | [sse-clean-51.txt](sse-clean-51.txt) · [regression-summary.json](regression-summary.json) |
| FT-TSK-01 | 同 `requestId` 同参重放 | 同任务号、不新增行 | 重复调用返回同任务，按租户、主体和 requestId 查库只有一行。重新发布后旧请求仍复用原行。 | 通过 | [snapshot-pin-retry.txt](snapshot-pin-retry.txt) · [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-TSK-02 | 同 `requestId` 异参 | 409 `REQUEST_REPLAY` | 官方 S1 的同号异参为 409 REQUEST_REPLAY。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-TSK-03 | 重复取消 | 不推进 `stateVersion`；终态取消 409 | 同一取消请求不推进状态版本。另对已成功的四步执行子任务取消，返回 200 OK，前后均 SUCCEEDED、stateVersion=4。细则要求该情形返回 409。 | 未满足 | [extra-facts.txt](extra-facts.txt) · [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-TSK-04 | 五类步骤映射 SKILL/FLOW/AGENT/MODEL/CONDITION | 步骤行落库且 `kind` 正确；非法 kind 拒绝；**经网关提交的任务须真被执行（R-36 前置：当前 `StepExecutionMapping.admit` 生产调用点 0）** | 当前候选 MODEL/AGENT/CONDITION/FLOW 均有真实成功回执，三路并发首发复用同一子任务，未知类型被拒。已发布的账号治理 SKILL 在执行受理失败，零业务运行。新草稿绑定该技能后评测 ERROR、预检 409。 | 未满足 | [mixed-third.txt](mixed-third.txt) · [pure-flow-execute.txt](pure-flow-execute.txt) · [skill-published.txt](skill-published.txt) · [skill-binding.txt](skill-binding.txt) · [a-extra.txt](a-extra.txt) |
| FT-TSK-05 | 计步上限 | a ≤6、b ≤4、c ≤8 | a 到发布预检已 7 次操作。b 两次操作进入运行记录，ADMIN 与 OPERATOR 均未能从该页找到失败明细。c 确认注册后进入技能详情为第 12 次操作，版本仍为草稿。 | 未满足 | [pf-continue.txt](pf-continue.txt) · [pf-execute.txt](pf-execute.txt) · [operator-ui.txt](operator-ui.txt) |
| FT-TSK-06 | WAITING_EXTERNAL 恢复 | RUNNING + RESUME 资格；重复恢复无重复副作用；**依赖 `TaskDispatcher` 调度拾取（R-36 前置）** | 本地数据库回归覆盖等待任务的恢复与重复请求。当前 E2 缺已授权并真正进入 WAITING_EXTERNAL 的计划技能调用，无法验证真实技能侧只产生一次副作用。 | 部分 | [regression-summary.json](regression-summary.json) · [skill-published.txt](skill-published.txt) |
| FT-TSK-07 | 对账端点 | OPERATOR 放行；APPROVER/SERVICE 403；数据与库内一致 | 本地 TaskReconciliationTest 覆盖角色、归属、处置及库内证据。E2 没有本轮可对账的真实外部步骤 call，未取得 OPERATOR 对其成功提交的回执。 | 部分 | [regression-summary.json](regression-summary.json) · [skill-published.txt](skill-published.txt) |
| FT-TSK-08 | 配置快照钉住 | 同 requestId 重放读到同一 `config_release` 快照；新发布后新任务拿新快照 | 公开加法流程从 v1 发布为 v2。旧任务 appver-6、新任务 appver-7，各自摘要与精确版本一致，旧请求复用原号。 | 通过 | [snapshot-pin-retry.txt](snapshot-pin-retry.txt) |
| FT-PLN-01 | 修订 CAS 并发 | 后者 409 `PLAN_REVISION_CONFLICT` | 同一 baseRevision 同步提交两条修订，一条 200，另一条 409 PLAN_REVISION_CONFLICT。 | 通过 | [a-extra.txt](a-extra.txt) |
| FT-PLN-02 | 校验器生效 | 循环依赖/未知依赖/非法 shape → INVALID + diagnostics，**不落 plan_step**，`canConfirm=false` | 循环、未知前置、非法 target/bindings 均 INVALID、具有具体诊断、canConfirm=false。逐 ID 查库均为零个 plan_step。 | 通过 | [a-extra.txt](a-extra.txt) · [extra-facts.txt](extra-facts.txt) |
| FT-PLN-03 | digest 绑定 | 改后执行 409 `PLAN_DIGEST_CHANGED` | S2 确认与执行时错误摘要被拒，正确摘要返回并钉住同一修订。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLN-04 | 重复确认 | 不追加 `confirm_seq`；`CONFIRMED_VALID` | 三份独立已确认修订重复确认，均 200 并保持 confirmSeq=1。 | 通过 | [formal-plan-replay.txt](formal-plan-replay.txt) |
| FT-PLN-05 | 执行与子任务 | 返回 `executionTaskId`+`pinnedDigest`；子任务 `purpose=EXECUTE`、`role=PLANNED_EXEC`、parent 回指 | 网关返回子任务号和固定摘要。SQL 核对 PLANNED_EXEC/EXECUTE、parent 指回、selected_revision 与唯一 subtask_receipt 的修订一致。 | 通过 | [extra-facts.txt](extra-facts.txt) · [r53-e2.txt](r53-e2.txt) |
| FT-PLN-06 | 规划子代理触发 | 受理事务内启动；重复不重复启动 | 首发与重放均为 200，返回完全相同的规划任务号，两次各读到 2 个子代理任务。 | 通过 | [a-extra.txt](a-extra.txt) |
| FT-PLN-07 | 计划详情只读页 | 展示修订链与 confirm 标记，无编辑入口 | ADMIN 深链与已确认计划的 OPERATOR 本人深链均被前端导航到 403，未能展示修订链。OPERATOR 当次确认成功且权限投影只有 /apps。 | 未满足 | [browser-spot.txt](browser-spot.txt) · [operator-ui.txt](operator-ui.txt) · [operator-grant.txt](operator-grant.txt) |
| FT-MEM-01 | 保存幂等 | 确定性 `memoryId`；异参 409 | S3 同号同参成功并返回同一 memoryId，同号异参 409 REQUEST_REPLAY。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-MEM-02 | 可见性矩阵 | 他人 PRIVATE 不可见；未配 `memoryPolicy` 时 SHARED 403（含 ADMIN）；配了 policy 后按 scopes 变化 | S3 跨所有者 PRIVATE 不可见，默认策略下 SHARED 读写按预期拒绝。另将允许 SHARED 读写的测试配置正式评测并发布，ADMIN 写共享仍 403 SCOPE_WRITE_DENIED。 | 未满足 | [m5-3-e2e-report.json](m5-3-e2e-report.json) · [assets-plus.txt](assets-plus.txt) |
| FT-MEM-03 | 版本 CAS | 409 `MEMORY_VERSION_CONFLICT` | 过期 CAS 为 409 MEMORY_VERSION_CONFLICT，正确基线更新后版本升为 2。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-MEM-04 | 删除与退出检索 | REVOKED 后检索不命中；重复删除幂等 | 撤销后退出搜索，详情 404，重复删除成功。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLG-01 | 插件发现闭环（**必须经 HTTP**） | 202 `{discoveryId,QUEUED,batchNo}` → RUNNING → SUCCEEDED；`changes.added` 可读 | 真实 HTTP 202 QUEUED，轮询获得 SUCCEEDED 和 changes.added，目录版本为 DISCOVERED。此次留档未单独捕获短暂的 RUNNING 状态。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLG-02 | 版本启用与授权 | 重复 grant 409 `PLUGIN_GRANT_EXISTS`；revoke 后 REVOKED | 启用成功、重复授权 409 PLUGIN_GRANT_EXISTS，回收后保留 REVOKED 记录。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLG-03 | 技能双轨注册 | GUIDE/SKILL 均可注册；engine 侧 `GET /v1/skills?kind=GUIDE` 有数据 | GUIDE 和 TOOL 经管理接口成功登记，管理列表可读。ADMIN 读运行入口 /v1/skills?kind=GUIDE 为 403 SYS-AUTH-403。 | 未满足 | [assets.txt](assets.txt) |
| FT-PLG-04 | MCP 档案与修订 | 同码 409 `MCP_CONNECTION_CONFLICT`；PUT 修订 +1；失败带 `UNREACHABLE`；无发布目录审核 409 | 同码 409 MCP_CONNECTION_CONFLICT，修订增加，无可用端点报告 UNREACHABLE，无发布批次的审核为 409。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLG-05 | MCP 真实线缆（E2） | 接真实 Streamable HTTP 服务端：握手/工具列表/调用三类请求正确；乱序批次 409 | 真实隔离 MCP 对照服务的握手、列工具和调用均 200，公开加一工具返回 8。平台 test/discover 为 UNREACHABLE，服务端收到的平台请求为 0。 | 未满足 | [mcp-wire-ready.txt](mcp-wire-ready.txt) |
| FT-AST-01 | manifest 分区编辑 | 版本 +1；差异可读；非法字段拒绝 | 非法 manifest 为 400；两次合法修订、过期基线 409、历史读 200，两个修订的摘要不同。 | 通过 | [assets.txt](assets.txt) · [manifest-history.txt](manifest-history.txt) |
| FT-AST-02 | 预检阻断 | 三处阻断（缺评测证据/守卫缺属性/提示词来源非法）各自给出条款号 | 空配置和无合格评测时发布预检有 409，UI 给出 manifest 字段问题。已配置真证据的加法应用放行。守卫缺属性、非法提示词来源与三个条款号未全部独立命中。 | 部分 | [assets.txt](assets.txt) · [pf-continue.txt](pf-continue.txt) · [pure-flow-revise.txt](pure-flow-revise.txt) |
| FT-AST-03 | 发布 digest | digest 固定；同内容重复发布 digest 一致 | 两个独立测试应用重放同一发布请求，各自版本号不变，候选与正式版本摘要完全相等。 | 通过 | [assets-plus.txt](assets-plus.txt) |
| FT-AST-04 | 提示词来源口径 | DIRECT/TEMPLATE 均可装配；未知值 409 `PROMPT_TEMPLATE_SNAPSHOT_MISMATCH`；空正文 409 | DIRECT 保存成功；TEMPLATE 创建成功并固定服务端摘要。未知来源在保存时为 400 INVALID_INPUT，空 DIRECT 正文可保存，空正文发布预检先返回评测门 409。 | 未满足 | [extra-facts.txt](extra-facts.txt) |
| FT-AST-05 | 模型引用冻结 | 发布快照含 `modelRefs`（bindingId+sha256+entry）；缺失则 `MODEL_NOT_CONFIGURED` | E2 发布快照含 entry=1 的 modelRefs、bindingId 和 sha256；该快照能实际运行。缺绑定时的 MODEL_NOT_CONFIGURED 本轮没有独立 E2 回执。 | 部分 | [prb1-main.txt](prb1-main.txt) · [regression-summary.json](regression-summary.json) |
| FT-AST-06 | 轻量装载清单 | ADMIN/BUILDER/OPERATOR 200；USER/SERVICE 403 `RESOURCE_MANIFEST_FORBIDDEN` | ADMIN、BUILDER、OPERATOR 获 200，USER 为 403 RESOURCE_MANIFEST_FORBIDDEN。真实集成票网关先拒 403 APP_BINDING_DENIED，与所列 SERVICE 原因码不一致。 | 未满足 | [role-matrix.txt](role-matrix.txt) |
| FT-INT-01 | 服务端出票四端点 | create/detail/events/result 全 200 | 真实集成凭据出的票，受理、详情、事件、结果四个入口均 200。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-INT-02 | 白名单外 | cancel/resume 403 `APP_BINDING_DENIED` + 审计 `INTEGRATION_PATH_FORBIDDEN`，日志不含密钥 | resume 为 403 APP_BINDING_DENIED，按同一 trace 查到 INTEGRATION_PATH_FORBIDDEN 审计。cancel 为 403 IAM_AUTHORITY_FORBIDDEN，未查到同 trace 的白名单审计。 | 未满足 | [audit-check.txt](audit-check.txt) |
| FT-INT-03 | Origin/密钥 | 未登记 Origin 403；错密钥 401 `INVALID_CREDENTIAL` | 未登记 Origin 被拒 403，错误密钥被拒 401 INVALID_CREDENTIAL。Origin 拒绝正文为非 JSON。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-INT-04 | 过期与撤销 | 旧票 401 `INTEGRATION_TICKET_EXPIRED`；撤销即刻失效 | 短票自然到期 401 INTEGRATION_TICKET_EXPIRED；撤销前新票可读，撤销后同一票立即 401。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-INT-05 | 直连 ApiKey 面 | 自报 `X-User-Tenant` 403 `INTEGRATION_CLIENT_IDENTITY_REJECTED` | 真实集成凭据自报租户头被拒 403 INTEGRATION_CLIENT_IDENTITY_REJECTED，且随即回收该凭据。 | 通过 | [role-matrix.txt](role-matrix.txt) |
| FT-MDL-01 | provider 注册 | 201；列表可见；USER 403；响应不含密钥 | 已有 DeepSeek 供应商列表 ADMIN 200、USER 403。隔离库复用同一端点及凭据引用登记测试别名，真实 ADMIN 写入口返回 403 SYS-AUTH-403，未达到 201。 | 未满足 | [assets.txt](assets.txt) · [model-registration.txt](model-registration.txt) |
| FT-MDL-02 | 连通测试 | 200 且返回真实供应商响应；错 key 给明确类别，**不静默成功** | 已有 DeepSeek 供应商和条目测试均返回 200，条目 HEALTHY，正式模型生成亦成功。错误模型凭据的供应商分类未取得独立实测。 | 部分 | [assets.txt](assets.txt) · [prb1-main.txt](prb1-main.txt) |
| FT-MDL-03 | entry 注册 | 201；entry id 可用于绑定 | 已有 entry 1 可发布与运行。使用同一供应商、同一 DeepSeek 模型登记隔离条目时，真实 ADMIN 返回 403 SYS-AUTH-403。 | 未满足 | [assets-plus.txt](assets-plus.txt) · [prb1-main.txt](prb1-main.txt) |
| FT-MDL-04 | 真实出话到终态 | run `SUCCEEDED`；`finish_reason` 可读；非桩出话 | 三轮真实回复、引擎 SUCCEEDED/FINAL_ANSWER、模型调用 SUCCEEDED。落库标准回复有 text/usage/toolCalls 等，供应商原始 finish_reason 未保留。 | 部分 | [browser.json](browser.json) · [gate-services.txt](gate-services.txt) · [finish-facts.txt](finish-facts.txt) |
| FT-MDL-05 | 计费对账 | prompt/completion/total 一致；差异需解释 | 逐调用比较供应商返回的 prompt/completion/total、平台 call_log 和 RECONCILED 状态。主栈发布实例还与 engine.run 用量三元组 52/17/69 一致。 | 通过 | [leaf-final.txt](leaf-final.txt) · [prb1-main.txt](prb1-main.txt) |
| FT-MDL-06 | 模型切换与压缩窗口 | 失败给专用码 `MODEL_SWITCH_COMPACTION_FAILED`；成功则事件留痕 | 本地 CompactionStoreTest 覆盖切换时的配对检查、MODEL_SWITCH_COMPACTION_FAILED 与路径恢复。E2 用当前唯一 DeepSeek 配置，未取得两个不同模型实切的回执。 | 部分 | [regression-summary.json](regression-summary.json) |
| FT-MDL-07 | 供应商异常 | 熔断与重试按配置生效；错误可读不 500 崩溃 | 隔离环境在真实授权链下受控返回 503，确认只有一次模型调用，CHAT 获结束帧；恢复已配置 DeepSeek 后，同会话下一轮成功。未覆盖完整熔断和重试组合。 | 部分 | [r52-failure.txt](r52-failure.txt) · [gate-services.txt](gate-services.txt) |
| FT-EVL-01 | 评测报告提交 | `POST /internal/evaluations/accepted`（monitor）200；缺字段/格式错 409；**iam 部署形态需 R-37 先定口径** | 真实评测提交并 ACCEPTED，发布预检按同报告 ID 放行。本地监控断言专项已跑，E2 服务间提交缺字段/格式错误两种 409 未齐。 | 部分 | [prb1-main.txt](prb1-main.txt) · [regression-summary.json](regression-summary.json) |
| FT-EVL-02 | 评测证据门 | 无报告时预检阻断（条款号可读）；有报告放行 | 未有合格证据的预检 409；加法算例经真实评测 ACCEPTED 后，预检查到同一报告并放行。 | 通过 | [pure-flow-revise.txt](pure-flow-revise.txt) · [prb1-main.txt](prb1-main.txt) |
| FT-EVL-03 | 发布链重放 | draft config 补 `modelBinding.modelEntryId` → precheck → commit → 新激活快照 `modelEntryId>0` 且 `modelRefs` 非空 → CHAT 出话 `SUCCEEDED` | 主栈专用应用真实评测、预检、commit、带模型摘要的激活快照及同版本运行 SUCCEEDED 完整留档。 | 通过 | [prb1-main.txt](prb1-main.txt) |
| SEC-01 | 五身份×敏感端点矩阵 | 逐端点 200/403 + 具体码；不许"任意 4xx 即通过" | 4 类门户身份与真实集成票分别访问 6 个敏感入口，逐行留 HTTP 与原因码。集成业务票与 OAuth workload 不同，另有 gateway→app 工作负载正例。 | 部分 | [role-matrix.txt](role-matrix.txt) · [workload.txt](workload.txt) |
| SEC-02 | 归属先于角色 | 真实 IAM 门户跨主体读会话/任务 403；核对原因与审计。资源隐藏类接口按其 404 契约另验 | 跨主体会话 403 SYS-AUTH-403、任务 403 TASK_OWNER_DENIED；任务同 trace 有引擎拒绝记录，检索四服务日志未找到会话的同 trace 审计。 | 部分 | [audit-check.txt](audit-check.txt) |
| SEC-03 | 确认中心投影 | total=四类之和；USER 403 `CONFIRMATION_CENTER_FORBIDDEN`；非法 `confirmableBy` 400 `TASK_CONFIRMABLE_INVALID` | 确认中心 total 与四类投影相等，普通身份无权，非法筛选为 400 TASK_CONFIRMABLE_INVALID。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| SEC-04 | IAM 负向五类（E2） | issuer 不符 / audience 不符 / scope 缺 / 吊销后旧票 / 越权资源 → 全部 401/403 且审计留痕 | E2 实测越权资源、凭据回收、自然过期及真实角色，尚未形成 issuer/audience/scope/撤销/资源五类各自的同 trace 审计套件。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) · [audit-check.txt](audit-check.txt) · [workload.txt](workload.txt) |
| SEC-05 | 服务间凭据 | 6 个 client 各自 `audience=urn:agent-platform:service:<id>`；错 audience 拒绝；client 密钥不落日志 | 六客户端有部署配置，真实 gateway→app 工作负载票据受众为 urn:agent-platform:service:app，目标 app 在线验签并获准。正式 workload 目录仅列 gateway→app 四个动作，未取得六个目标的全套实票。 | 部分 | [workload.txt](workload.txt) · [regression-summary.json](regression-summary.json) |
| SEC-06 | release gate | gate 未置位时服务入口拒绝（在受控容器上验，不污染 E2 主栈） | 隔离运行同候选镜像、关闭启动门禁时进程退出 78。R-22 发布负责人独立签认另行待核对。 | 通过 | [gate-services.txt](gate-services.txt) |
| SEC-07 | 用户票据不越权（票由 R-26 端点铸造） | USER 票据调 ADMIN 端点 403；隧道/转发不改变身份；伪造 HS256 票一律 401 | 真实 USER 拒绝多个管理路由；本地可信解码/工作负载用例及 E2 真实集成票单列。未把伪造票提交为 E2 功能样本。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) · [regression-summary.json](regression-summary.json) |
| FT-WEB-01 | 全量 vitest | 与基线逐例一致、零新增（当前 0F/634P） | 83 个 vitest 文件全部通过，共 638 项，零失败。 | 通过 | [regression-summary.json](regression-summary.json) |
| FT-WEB-02 | `vue-tsc` + 构建 | 0 error | 冻结候选 vue-tsc --noEmit 成功，管理端、WebApp 和嵌入端三个生产 bundle 均构建成功。 | 通过 | [regression-summary.json](regression-summary.json) |
| FT-WEB-03 | 真实 API 走查（E2） | 无 4xx/5xx、无 console error（**前置 R-28，修好前记未测**） | 三轮真实用户会话与 48 个按权限投影判断的页面组合通过，核心对话没有 HTTP 或浏览器错误。额外手工实测的计划深链、正式运行列表存在拒绝。 | 部分 | [browser.json](browser.json) · [page-matrix.json](page-matrix.json) · [operator-ui.txt](operator-ui.txt) |
| FT-WEB-04 | 双角色走查 | ADMIN + USER 权限可见性正确 | ADMIN/USER 两个真实主体按各自后端页面授权走查，8 类页面 × 3 种宽度共 48 个组合，预期放行和预期拒绝分别核对。 | 通过 | [page-matrix.json](page-matrix.json) |
| FT-WEB-05 | 响应式/亮色 | 1440/1024/768 + 亮色；无横向破坏、对比度达标 | 三种宽度无横向溢出。亮色下 1440 宽可见实色文本中，管理页 Ctrl K 对比度为 4.39，使用页“新建会话”为 3.62，两处均低于正常文字门槛 4.5。 | 未满足 | [page-matrix.json](page-matrix.json) · [browser-spot.txt](browser-spot.txt) |
