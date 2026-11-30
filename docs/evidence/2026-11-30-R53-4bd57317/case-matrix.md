# A 批逐项记录

冻结候选 4bd57317。八场景 191 个断言见独立报告。下表按 09 §3 对专项单独判定。

| 用例 | 操作 | 09 判据 | 判定 | 本轮结果 | 证据 |
| --- | --- | --- | --- | --- | --- |
| FT-SES-01 | 会话列表分页与过滤 | 按受理人过滤；`limit` 上限生效；顺序稳定 | 通过 | 按本人过滤、顺序与分页游标均已核验。 | [catalog-tests](catalog-tests.json) |
| FT-SES-02 | 发送→流式帧 | 帧序稳定；`assistant/message` 帧 data 为合法 JSON；断线可续 | 通过 | 流式四种帧可断线续读。 | [catalog-tests](catalog-tests.json) |
| FT-SES-03 | 事件游标排他 | 只返回 seq>N；`nextAfterSeq`=最后扫描 seq（不 +1） | 通过 | 游标排他与 nextAfterSeq 断言通过。 | [catalog-tests](catalog-tests.json) |
| FT-SES-04 | 诊断视图权限 | 仅 OPERATOR/ADMIN；USER/BUILDER 403 `SESSION_DIAGNOSTIC_VIEW_FORBIDDEN` | 通过 | 四个门户角色实测本人诊断；S8 复核权限矩阵。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-SES-05 | 非 ASCII 逐字节 | 收到字节等于原文（UTF-8） | 通过 | 逐帧 UTF-8 严格解码。 | [catalog-tests](catalog-tests.json) |
| FT-SES-06 | SSE 背压与连接上限 | 慢消费者断开并写审计；超限 429 `SESSION_SSE_CONNECTION_LIMIT` | 部分 | 50 个读流保持，第 51 个返回 429；慢消费者断流未单独实测。 | [sse-capacity](sse-capacity.json) |
| FT-TSK-01 | 同 `requestId` 同参重放 | 同任务号、不新增行 | 通过 | 同号重放复用原行，发布 v2 后仍返回 v1 任务。 | [snapshot-replay](snapshot-replay.json) |
| FT-TSK-02 | 同 `requestId` 异参 | 409 `REQUEST_REPLAY` | 通过 | S1 同号异参返回 409。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-TSK-03 | 重复取消 | 不推进 `stateVersion`；终态取消 409 | 部分 | 已验证同一取消请求复用状态版本，成功终态的 409 判据待补。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-TSK-04 | 五类步骤映射 SKILL/FLOW/AGENT/MODEL/CONDITION | 步骤行落库且 `kind` 正确；非法 kind 拒绝；**经网关提交的任务须真被执行（R-36 前置：当前 `StepExecutionMapping.admit` 生产调用点 0）** | 未满足 | 版本和摘要已固定，真实 IAM 执行和回调取得唯一拒绝事实；独立技能的业务成功出站仍待补。 | [skill-plan](skill-plan.json) |
| FT-TSK-05 | 计步上限 | a ≤6、b ≤4、c ≤8 | 未满足 | a、b、c 为 7、2、12 步，a 和 c 超出 6、8 步门槛。 | [browser](browser.json) |
| FT-TSK-06 | WAITING_EXTERNAL 恢复 | RUNNING + RESUME 资格；重复恢复无重复副作用；**依赖 `TaskDispatcher` 调度拾取（R-36 前置）** | 部分 | S1 已验证取消及终态恢复约束，WAITING_EXTERNAL 正证未取得。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-TSK-07 | 对账端点 | OPERATOR 放行；APPROVER/SERVICE 403；数据与库内一致 | 部分 | 已有本人任务与步骤事实，独立对账端点待补。 | [diamond](diamond.json) |
| FT-TSK-08 | 配置快照钉住 | 同 requestId 重放读到同一 `config_release` 快照；新发布后新任务拿新快照 | 通过 | v1/v2 引用分离、两个摘要分别匹配、原 requestId 未生成新行。 | [snapshot-replay](snapshot-replay.json) |
| FT-PLN-01 | 修订 CAS 并发 | 后者 409 `PLAN_REVISION_CONFLICT` | 通过 | 并发修订为 200 与 409 PLAN_REVISION_CONFLICT。 | [catalog-tests](catalog-tests.json) |
| FT-PLN-02 | 校验器生效 | 循环依赖/未知依赖/非法 shape → INVALID + diagnostics，**不落 plan_step**，`canConfirm=false` | 部分 | 三个非法修订返回 INVALID 且不可确认，未单独计数非法修订下的 plan_step。 | [catalog-tests](catalog-tests.json) |
| FT-PLN-03 | digest 绑定 | 改后执行 409 `PLAN_DIGEST_CHANGED` | 部分 | S2 实测错摘要拒绝，确认后再次执行的精确错误码见 A 场景，缺少变更已确认计划内容后的专项。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-PLN-04 | 重复确认 | 不追加 `confirm_seq`；`CONFIRMED_VALID` | 通过 | 重复确认返回相同 confirmSeq。 | [catalog-tests](catalog-tests.json) |
| FT-PLN-05 | 执行与子任务 | 返回 `executionTaskId`+`pinnedDigest`；子任务 `purpose=EXECUTE`、`role=PLANNED_EXEC`、parent 回指 | 通过 | 执行返回唯一子任务，父子终态与一份回执匹配。 | [diamond](diamond.json) |
| FT-PLN-06 | 规划子代理触发 | 受理事务内启动；重复不重复启动 | 通过 | 两次请求命中相同计划任务，子任务数均为 2。 | [catalog-tests](catalog-tests.json) |
| FT-PLN-07 | 计划详情只读页 | 展示修订链与 confirm 标记，无编辑入口 | 未满足 | 浏览器计划深链跳到拒绝页。 | [browser](browser.json) |
| FT-MEM-01 | 保存幂等 | 确定性 `memoryId`；异参 409 | 通过 | S3 同号同参复用 ID、同号异参 409。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-MEM-02 | 可见性矩阵 | 他人 PRIVATE 不可见；未配 `memoryPolicy` 时 SHARED 403（含 ADMIN）；配了 policy 后按 scopes 变化 | 部分 | 已覆盖私有读写和共享拒绝，新增共享策略发布后写入仍被拒绝。 | [catalog-tests](catalog-tests.json) |
| FT-MEM-03 | 版本 CAS | 409 `MEMORY_VERSION_CONFLICT` | 通过 | S3 校验旧版本冲突。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-MEM-04 | 删除与退出检索 | REVOKED 后检索不命中；重复删除幂等 | 通过 | S3 覆盖删除撤销及检索。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-PLG-01 | 插件发现闭环（**必须经 HTTP**） | 202 `{discoveryId,QUEUED,batchNo}` → RUNNING → SUCCEEDED；`changes.added` 可读 | 通过 | S4 经 HTTP 受理发现批次、轮询成功并核对变更。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-PLG-02 | 版本启用与授权 | 重复 grant 409 `PLUGIN_GRANT_EXISTS`；revoke 后 REVOKED | 通过 | S4 覆盖启用、授权冲突和回收。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-PLG-03 | 技能双轨注册 | GUIDE/SKILL 均可注册；engine 侧 `GET /v1/skills?kind=GUIDE` 有数据 | 部分 | 管理面 TOOL/GUIDE 可登记，用户侧 GUIDE 读取 403。 | [next-assets](next-assets.json) |
| FT-PLG-04 | MCP 档案与修订 | 同码 409 `MCP_CONNECTION_CONFLICT`；PUT 修订 +1；失败带 `UNREACHABLE`；无发布目录审核 409 | 通过 | S5 已验证建档、修订和失败投影。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-PLG-05 | MCP 真实线缆（E2） | 接真实 Streamable HTTP 服务端：握手/工具列表/调用三类请求正确；乱序批次 409 | 未满足 | 平台到测试 MCP 没有实际线缆请求，discover 归为 UNREACHABLE。 | [catalog-tests](catalog-tests.json) |
| FT-AST-01 | manifest 分区编辑 | 版本 +1；差异可读；非法字段拒绝 | 通过 | 前后两版本清单、字段校验和修订冲突均已核对。 | [next-assets](next-assets.json) |
| FT-AST-02 | 预检阻断 | 三处阻断（缺评测证据/守卫缺属性/提示词来源非法）各自给出条款号 | 部分 | 取得缺评测阻断与具备报告后放行，另外两个非法来源条款缺本轮证据。 | [skill-plan](skill-plan.json) |
| FT-AST-03 | 发布 digest | digest 固定；同内容重复发布 digest 一致 | 通过 | 重放版本号未变，发布与读回摘要一致。 | [catalog-tests](catalog-tests.json) |
| FT-AST-04 | 提示词来源口径 | DIRECT/TEMPLATE 均可装配；未知值 409 `PROMPT_TEMPLATE_SNAPSHOT_MISMATCH`；空正文 409 | 部分 | 已读取已发布应用模型绑定，独立提示词版本来源待核。 | [b-publication](b-publication.json) |
| FT-AST-05 | 模型引用冻结 | 发布快照含 `modelRefs`（bindingId+sha256+entry）；缺失则 `MODEL_NOT_CONFIGURED` | 部分 | 有模型引用的版本成功运行，缺失引用的专用拒绝码待核。 | [b-publication](b-publication.json) |
| FT-AST-06 | 轻量装载清单 | ADMIN/BUILDER/OPERATOR 200；USER/SERVICE 403 `RESOURCE_MANIFEST_FORBIDDEN` | 通过 | S8 与五身份矩阵复核资源清单权限。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-INT-01 | 服务端出票四端点 | create/detail/events/result 全 200 | 通过 | 真实集成出票及四端点，另核对 SGV 下载。 | [sgv](sgv.json) |
| FT-INT-02 | 白名单外 | cancel/resume 403 `APP_BINDING_DENIED` + 审计 `INTEGRATION_PATH_FORBIDDEN`，日志不含密钥 | 部分 | 跨应用 403 已核；cancel、resume 和对应审计单列核对。 | [sgv](sgv.json) |
| FT-INT-03 | Origin/密钥 | 未登记 Origin 403；错密钥 401 `INVALID_CREDENTIAL` | 通过 | S7 非登记 Origin 和错误凭据均被拒。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-INT-04 | 过期与撤销 | 旧票 401 `INTEGRATION_TICKET_EXPIRED`；撤销即刻失效 | 通过 | 自然到期与撤销后拒绝按 S7 复核。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-INT-05 | 直连 ApiKey 面 | 自报 `X-User-Tenant` 403 `INTEGRATION_CLIENT_IDENTITY_REJECTED` | 部分 | 已验凭据出票及跨应用访问，直连身份头拒绝未独立取证。 | [sgv](sgv.json) |
| FT-MDL-01 | provider 注册 | 201；列表可见；USER 403；响应不含密钥 | 未满足 | 可列现有供应商，新建供应商 403。 | [next-model-registration](next-model-registration.json) |
| FT-MDL-02 | 连通测试 | 200 且返回真实供应商响应；错 key 给明确类别，**不静默成功** | 部分 | 现有供应商与模型入口的连通操作已返回 200，新增供应商闭环受阻。 | [next-assets](next-assets.json) |
| FT-MDL-03 | entry 注册 | 201；entry id 可用于绑定 | 未满足 | 新建测试模型入口返回 403。 | [catalog-tests](catalog-tests.json) |
| FT-MDL-04 | 真实出话到终态 | run `SUCCEEDED`；`finish_reason` 可读；非桩出话 | 通过 | 真实 DeepSeek 到 SUCCEEDED。 | [b-publication](b-publication.json) |
| FT-MDL-05 | 计费对账 | prompt/completion/total 一致；差异需解释 | 通过 | 输入、输出、总计三项完全对上。 | [b-publication](b-publication.json) |
| FT-MDL-06 | 模型切换与压缩窗口 | 失败给专用码 `MODEL_SWITCH_COMPACTION_FAILED`；成功则事件留痕 | 部分 | 对话主线已实测，切换与压缩窗口完整证据待补。 | [a-eight-scenes](a-eight-scenes.json) |
| FT-MDL-07 | 供应商异常 | 熔断与重试按配置生效；错误可读不 500 崩溃 | 部分 | 受控 503 已验证会话终结与继续提问，配置熔断及重试阈值未完整覆盖。 | [r52](r52.json) |
| FT-EVL-01 | 评测报告提交 | `POST /internal/evaluations/accepted`（monitor）200；缺字段/格式错 409；**iam 部署形态需 R-37 先定口径** | 部分 | 真实评测获得 ACCEPTED，内部回执接口的非法字段矩阵未完整覆盖。 | [b-publication](b-publication.json) |
| FT-EVL-02 | 评测证据门 | 无报告时预检阻断（条款号可读）；有报告放行 | 通过 | 预检读取同一评测号，发布提交 200。 | [skill-plan](skill-plan.json) |
| FT-EVL-03 | 发布链重放 | draft config 补 `modelBinding.modelEntryId` → precheck → commit → 新激活快照 `modelEntryId>0` 且 `modelRefs` 非空 → CHAT 出话 `SUCCEEDED` | 通过 | 发布时固定模型引用，按该版本运行成功并对账。 | [b-publication](b-publication.json) |
| SEC-01 | 五身份×敏感端点矩阵 | 逐端点 200/403 + 具体码；不许"任意 4xx 即通过" | 部分 | 五身份敏感路由已请求，部分 503 需见原表。 | [next-role-matrix](next-role-matrix.json) |
| SEC-02 | 归属先于角色 | 真实 IAM 门户跨主体读会话/任务 403；核对原因与审计。资源隐藏类接口按其 404 契约另验 | 通过 | S1/S2 与额外授权断言覆盖跨主体拒绝。 | [a-eight-scenes](a-eight-scenes.json) |
| SEC-03 | 确认中心投影 | total=四类之和；USER 403 `CONFIRMATION_CENTER_FORBIDDEN`；非法 `confirmableBy` 400 `TASK_CONFIRMABLE_INVALID` | 通过 | S6 计数、角色隔离与投影断言通过。 | [a-eight-scenes](a-eight-scenes.json) |
| SEC-04 | IAM 负向五类（E2） | issuer 不符 / audience 不符 / scope 缺 / 吊销后旧票 / 越权资源 → 全部 401/403 且审计留痕 | 部分 | 已验跨主体、过期及撤销，五类负向仅按实得证据计。 | [a-eight-scenes](a-eight-scenes.json) |
| SEC-05 | 服务间凭据 | 6 个 client 各自 `audience=urn:agent-platform:service:<id>`；错 audience 拒绝；client 密钥不落日志 | 部分 | gateway→app workload 实际签发在线验签，其他工作负载路径待补。 | [next-workload](next-workload.json) |
| SEC-06 | release gate | gate 未置位时服务入口拒绝（在受控容器上验，不污染 E2 主栈） | 部分 | 此前主栈门禁反例已记录，本轮无独立发布负责人置位签认。 | [b-publication](b-publication.json) |
| SEC-07 | 用户票据不越权（票由 R-26 端点铸造） | USER 票据调 ADMIN 端点 403；隧道/转发不改变身份；伪造 HS256 票一律 401 | 部分 | 低权限用户在管理路由被拒，完整票种矩阵待补。 | [next-role-matrix](next-role-matrix.json) |
| FT-WEB-01 | 全量 vitest | 与基线逐例一致、零新增（当前 0F/634P） | 通过 | 默认并发第一次三个用例超时；同一候选双 worker 全量 638/638。 | [regression](regression.json) |
| FT-WEB-02 | `vue-tsc` + 构建 | 0 error | 通过 | vue-tsc 与三个生产构建通过。 | [regression](regression.json) |
| FT-WEB-03 | 真实 API 走查（E2） | 无 4xx/5xx、无 console error（**前置 R-28，修好前记未测**） | 部分 | 两角色 48 个页面组合符合预期，另外的计划深链受拒。 | [browser](browser.json) |
| FT-WEB-04 | 双角色走查 | ADMIN + USER 权限可见性正确 | 通过 | 双角色、三种宽度、八个页面的预期显示与拒绝匹配。 | [browser](browser.json) |
| FT-WEB-05 | 响应式/亮色 | 1440/1024/768 + 亮色；无横向破坏、对比度达标 | 未满足 | 48 个页面组合无横向溢出，额外亮色实测 Ctrl K 对比度 4.39，要求 4.5。 | [browser](browser.json) |

合计，通过 33、部分 23、未满足 7。
