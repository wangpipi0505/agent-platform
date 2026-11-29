# 11 月 30 日逐例执行表

FT 九域按台账 §7.12.2。另列 09 §3 的模型和评测十例，供恢复测试时使用。行中“部分”指同轮证据只覆盖了所列分支，原始场景的通过数单独统计。

共 63 例。通过 13，失败 2，部分 19，未执行 29。

| 用例 | 操作 | 预期（09 §3） | 本轮实测 | 判定 | 证据 |
| --- | --- | --- | --- | --- | --- |
| FT-SES-01 | 会话列表分页与过滤 | 按受理人过滤；`limit` 上限生效；顺序稳定 | USER 创建两条、ADMIN 创建一条。USER 两次列表顺序相同、仅见本人；1 条分页游标排他，limit=201 返回 400 SESSION_LIST_LIMIT_INVALID。 | 通过 | [ft-session.txt](ft-session.txt) |
| FT-SES-02 | 发送→流式帧 | 帧序稳定；`assistant/message` 帧 data 为合法 JSON；断线可续 | 受理 200，SSE 能断点读取 seq 1、2；模型调用失败后仅有 turn/start、user/message，后续轮次 409。R-52。 | 失败 | [ft-session.txt](ft-session.txt) · [turn-followup.txt](turn-followup.txt) · [authority-facts.txt](authority-facts.txt) |
| FT-SES-03 | 事件游标排他 | 只返回 seq>N；`nextAfterSeq`=最后扫描 seq（不 +1） | 在此轮的两个可见事件中 afterSeq=1 仅读到 2，水位为 2。隐藏事件及完整轮次尾帧留待复跑。 | 部分 | [ft-session.txt](ft-session.txt) |
| FT-SES-04 | 诊断视图权限 | 仅 OPERATOR/ADMIN；USER/BUILDER 403 `SESSION_DIAGNOSTIC_VIEW_FORBIDDEN` | USER 403 SESSION_DIAGNOSTIC_VIEW_FORBIDDEN，授权 OPERATOR 的本人诊断 200；五身份未齐。 | 部分 | [ft-session.txt](ft-session.txt) · [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-SES-05 | 非 ASCII 逐字节 | 收到字节等于原文（UTF-8） | 严格 UTF-8 解码的 user/message 含中文和 emoji；未收到可比对的 assistant/message。 | 部分 | [ft-session.txt](ft-session.txt) · [turn-followup.txt](turn-followup.txt) |
| FT-SES-06 | SSE 背压与连接上限 | 慢消费者断开并写审计；超限 429 `SESSION_SSE_CONNECTION_LIMIT` | R-52 触发顺序中断。 | 未执行 | — |
| FT-TSK-01 | 同 `requestId` 同参重放 | 同任务号、不新增行 | S1 同号同参重放返回原任务号，未另取该 requestId 的行数。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-TSK-02 | 同 `requestId` 异参 | 409 `REQUEST_REPLAY` | S1 同号异参 409 REQUEST_REPLAY。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-TSK-03 | 重复取消 | 不推进 `stateVersion`；终态取消 409 | S1 本人连续取消 200、状态版本相同；另一个已完成任务的取消分支未单独复测。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) · [scenes.txt](scenes.txt) |
| FT-TSK-04 | 五类步骤映射 SKILL/FLOW/AGENT/MODEL/CONDITION | 步骤行落库且 `kind` 正确；非法 kind 拒绝；**经网关提交的任务须真被执行（R-36 前置：当前 `StepExecutionMapping.admit` 生产调用点 0）** | R-52 触发顺序中断。 | 未执行 | — |
| FT-TSK-05 | 计步上限 | a ≤6、b ≤4、c ≤8 | R-52 触发顺序中断。 | 未执行 | — |
| FT-TSK-06 | WAITING_EXTERNAL 恢复 | RUNNING + RESUME 资格；重复恢复无重复副作用；**依赖 `TaskDispatcher` 调度拾取（R-36 前置）** | R-52 触发顺序中断。 | 未执行 | — |
| FT-TSK-07 | 对账端点 | OPERATOR 放行；APPROVER/SERVICE 403；数据与库内一致 | R-52 触发顺序中断。 | 未执行 | — |
| FT-TSK-08 | 配置快照钉住 | 同 requestId 重放读到同一 `config_release` 快照；新发布后新任务拿新快照 | R-52 触发顺序中断。 | 未执行 | — |
| FT-PLN-01 | 修订 CAS 并发 | 后者 409 `PLAN_REVISION_CONFLICT` | S2 重用旧 baseRevision 命中 409 PLAN_REVISION_CONFLICT，未另外同步发起并发写入。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLN-02 | 校验器生效 | 循环依赖/未知依赖/非法 shape → INVALID + diagnostics，**不落 plan_step**，`canConfirm=false` | R-52 触发顺序中断。 | 未执行 | — |
| FT-PLN-03 | digest 绑定 | 改后执行 409 `PLAN_DIGEST_CHANGED` | S2 对错误摘要执行，409 PLAN_DIGEST_CHANGED。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLN-04 | 重复确认 | 不追加 `confirm_seq`；`CONFIRMED_VALID` | 首轮同一确认重放 503，序号一致性断言随之失败；三组独立计划同参重放均 200，confirmSeq=1。全场景初轮保留失败。 | 失败 | [m5-3-e2e-report.json](m5-3-e2e-report.json) · [plan-replay.txt](plan-replay.txt) |
| FT-PLN-05 | 执行与子任务 | 返回 `executionTaskId`+`pinnedDigest`；子任务 `purpose=EXECUTE`、`role=PLANNED_EXEC`、parent 回指 | S2 返回执行任务号、pinnedDigest，子任务用途 EXECUTE、parentTaskId 正确。未单核 role 字段。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLN-06 | 规划子代理触发 | 受理事务内启动；重复不重复启动 | R-52 触发顺序中断。 | 未执行 | — |
| FT-PLN-07 | 计划详情只读页 | 展示修订链与 confirm 标记，无编辑入口 | R-52 触发顺序中断。 | 未执行 | — |
| FT-MEM-01 | 保存幂等 | 确定性 `memoryId`；异参 409 | S3 同请求号同参返回原 memoryId，异参 409 REQUEST_REPLAY。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-MEM-02 | 可见性矩阵 | 他人 PRIVATE 不可见；未配 `memoryPolicy` 时 SHARED 403（含 ADMIN）；配了 policy 后按 scopes 变化 | S3 本人可见、他人列表不可见，未配策略时 USER 和 ADMIN 写 SHARED 均 403。另配策略分支未执行。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-MEM-03 | 版本 CAS | 409 `MEMORY_VERSION_CONFLICT` | S3 过期版本写 409 MEMORY_VERSION_CONFLICT，按当前版本写 200，版本加一。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-MEM-04 | 删除与退出检索 | REVOKED 后检索不命中；重复删除幂等 | S3 撤销后退出检索、单条 404，重复删除返回 REVOKED。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLG-01 | 插件发现闭环（**必须经 HTTP**） | 202 `{discoveryId,QUEUED,batchNo}` → RUNNING → SUCCEEDED；`changes.added` 可读 | S4 HTTP 受理 202/QUEUED、有批号，轮询 SUCCEEDED 且 changes.added 可读，未单独留取中间 RUNNING。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLG-02 | 版本启用与授权 | 重复 grant 409 `PLUGIN_GRANT_EXISTS`；revoke 后 REVOKED | S4 enable、grant 成功，重复授权 409 PLUGIN_GRANT_EXISTS，回收后 REVOKED。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLG-03 | 技能双轨注册 | GUIDE/SKILL 均可注册；engine 侧 `GET /v1/skills?kind=GUIDE` 有数据 | R-52 触发顺序中断。 | 未执行 | — |
| FT-PLG-04 | MCP 档案与修订 | 同码 409 `MCP_CONNECTION_CONFLICT`；PUT 修订 +1；失败带 `UNREACHABLE`；无发布目录审核 409 | S5 同码 409 MCP_CONNECTION_CONFLICT，修订加一，连接错误 UNREACHABLE，无目录审核 409。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-PLG-05 | MCP 真实线缆（E2） | 接真实 Streamable HTTP 服务端：握手/工具列表/调用三类请求正确；乱序批次 409 | R-52 触发顺序中断。 | 未执行 | — |
| FT-AST-01 | manifest 分区编辑 | 版本 +1；差异可读；非法字段拒绝 | R-52 触发顺序中断。 | 未执行 | — |
| FT-AST-02 | 预检阻断 | 三处阻断（缺评测证据/守卫缺属性/提示词来源非法）各自给出条款号 | R-52 触发顺序中断。 | 未执行 | — |
| FT-AST-03 | 发布 digest | digest 固定；同内容重复发布 digest 一致 | R-52 触发顺序中断。 | 未执行 | — |
| FT-AST-04 | 提示词来源口径 | DIRECT/TEMPLATE 均可装配；未知值 409 `PROMPT_TEMPLATE_SNAPSHOT_MISMATCH`；空正文 409 | R-52 触发顺序中断。 | 未执行 | — |
| FT-AST-05 | 模型引用冻结 | 发布快照含 `modelRefs`（bindingId+sha256+entry）；缺失则 `MODEL_NOT_CONFIGURED` | R-52 触发顺序中断。 | 未执行 | — |
| FT-AST-06 | 轻量装载清单 | ADMIN/BUILDER/OPERATOR 200；USER/SERVICE 403 `RESOURCE_MANIFEST_FORBIDDEN` | S8 ADMIN、BUILDER、OPERATOR 200，USER 403 RESOURCE_MANIFEST_FORBIDDEN，集成 SERVICE 从网关被 403 APP_BINDING_DENIED 拒绝；入口码差异需按该票白名单核对。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) · [criteria.diff](criteria.diff) |
| FT-INT-01 | 服务端出票四端点 | create/detail/events/result 全 200 | S7 真票受理、详情、事件和结果四个端点均返回 200。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-INT-02 | 白名单外 | cancel/resume 403 `APP_BINDING_DENIED` + 审计 `INTEGRATION_PATH_FORBIDDEN`，日志不含密钥 | S7 resume 返回 403 APP_BINDING_DENIED；cancel、同 trace 审计行和脱敏未配对复核。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-INT-03 | Origin/密钥 | 未登记 Origin 403；错密钥 401 `INVALID_CREDENTIAL` | S7 错密钥 401 INVALID_CREDENTIAL，未登记 Origin 403；后者未取得 JSON 业务码，与 11-27 基线相同。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-INT-04 | 过期与撤销 | 旧票 401 `INTEGRATION_TICKET_EXPIRED`；撤销即刻失效 | S7 自然过期 401 INTEGRATION_TICKET_EXPIRED；有效期内撤销后立即 401 IAM_AUTHORITY_UNAUTHORIZED。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-INT-05 | 直连 ApiKey 面 | 自报 `X-User-Tenant` 403 `INTEGRATION_CLIENT_IDENTITY_REJECTED` | R-52 触发顺序中断。 | 未执行 | — |
| FT-MDL-01 | provider 注册 | 201；列表可见；USER 403；响应不含密钥 | R-52 触发顺序中断。 | 未执行 | — |
| FT-MDL-02 | 连通测试 | 200 且返回真实供应商响应；错 key 给明确类别，**不静默成功** | R-52 触发顺序中断。 | 未执行 | — |
| FT-MDL-03 | entry 注册 | 201；entry id 可用于绑定 | R-52 触发顺序中断。 | 未执行 | — |
| FT-MDL-04 | 真实出话到终态 | run `SUCCEEDED`；`finish_reason` 可读；非桩出话 | 主栈探针成功，32 字符精确匹配且已核对模型流水；未单采 finish_reason。隔离 USER 出现 R-52。 | 部分 | [model-probe.json](model-probe.json) · [run-evidence.txt](run-evidence.txt) |
| FT-MDL-05 | 计费对账 | prompt/completion/total 一致；差异需解释 | 主栈同一 run 的 call_log 与输出 usage 均为 63/61/124，未独立取得供应商侧账单或原始 usage。 | 部分 | [run-evidence.txt](run-evidence.txt) |
| FT-MDL-06 | 模型切换与压缩窗口 | 失败给专用码 `MODEL_SWITCH_COMPACTION_FAILED`；成功则事件留痕 | R-52 触发顺序中断。 | 未执行 | — |
| FT-MDL-07 | 供应商异常 | 熔断与重试按配置生效；错误可读不 500 崩溃 | 取得一次模型网关 FAILED/SYS-MODEL-503 回执，实际供应商原始 HTTP 码和完整熔断/重试矩阵未采集。 | 部分 | [turn-history.txt](turn-history.txt) |
| FT-EVL-01 | 评测报告提交 | `POST /internal/evaluations/accepted`（monitor）200；缺字段/格式错 409；**iam 部署形态需 R-37 先定口径** | R-52 触发顺序中断。 | 未执行 | — |
| FT-EVL-02 | 评测证据门 | 无报告时预检阻断（条款号可读）；有报告放行 | R-52 触发顺序中断。 | 未执行 | — |
| FT-EVL-03 | 发布链重放 | draft config 补 `modelBinding.modelEntryId` → precheck → commit → 新激活快照 `modelEntryId>0` 且 `modelRefs` 非空 → CHAT 出话 `SUCCEEDED` | R-52 触发顺序中断。 | 未执行 | — |
| SEC-01 | 五身份×敏感端点矩阵 | 逐端点 200/403 + 具体码；不许"任意 4xx 即通过" | S8 五类身份已覆盖所列入口；逐敏感端点、五身份全组合未执行。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| SEC-02 | 归属先于角色 | 真实 IAM 门户跨主体读会话/任务 403；核对原因与审计。资源隐藏类接口按其 404 契约另验 | S8 跨主体读会话 403 SYS-AUTH-403，跨主体读任务 403 TASK_OWNER_DENIED。门户口径已同步；未配齐两条同 trace 审计回执。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) · [criteria.diff](criteria.diff) |
| SEC-03 | 确认中心投影 | total=四类之和；USER 403 `CONFIRMATION_CENTER_FORBIDDEN`；非法 `confirmableBy` 400 `TASK_CONFIRMABLE_INVALID` | S6 总数等于四类之和，USER 管理计数 403 CONFIRMATION_CENTER_FORBIDDEN，非法筛选 400 TASK_CONFIRMABLE_INVALID。 | 通过 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| SEC-04 | IAM 负向五类（E2） | issuer 不符 / audience 不符 / scope 缺 / 吊销后旧票 / 越权资源 → 全部 401/403 且审计留痕 | S7/S8 覆盖撤销和范围外访问；五类 IAM 负向及关联审计未齐。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| SEC-05 | 服务间凭据 | 6 个 client 各自 `audience=urn:agent-platform:service:<id>`；错 audience 拒绝；client 密钥不落日志 | R-52 触发顺序中断。 | 未执行 | — |
| SEC-06 | release gate | gate 未置位时服务入口拒绝（在受控容器上验，不污染 E2 主栈） | R-52 触发顺序中断。 | 未执行 | — |
| SEC-07 | 用户票据不越权（票由 R-26 端点铸造） | USER 票据调 ADMIN 端点 403；隧道/转发不改变身份；伪造 HS256 票一律 401 | S8 USER 调管理端点 403；其他票据来源及未受信票据分支未在本轮执行。 | 部分 | [m5-3-e2e-report.json](m5-3-e2e-report.json) |
| FT-WEB-01 | 全量 vitest | 与基线逐例一致、零新增（当前 0F/634P） | 首跑 632/638。构建结束后单 worker 全量复验 83 文件 638/638，保留两个原始结果。 | 通过 | [vitest.txt](vitest.txt) · [vitest-recheck.txt](vitest-recheck.txt) |
| FT-WEB-02 | `vue-tsc` + 构建 | 0 error | vue-tsc 和三个生产入口构建全部成功。 | 通过 | [web-build.txt](web-build.txt) |
| FT-WEB-03 | 真实 API 走查（E2） | 无 4xx/5xx、无 console error（**前置 R-28，修好前记未测**） | R-52 触发顺序中断。 | 未执行 | — |
| FT-WEB-04 | 双角色走查 | ADMIN + USER 权限可见性正确 | R-52 触发顺序中断。 | 未执行 | — |
| FT-WEB-05 | 响应式/亮色 | 1440/1024/768 + 亮色；无横向破坏、对比度达标 | R-52 触发顺序中断。 | 未执行 | — |

## 六类错误码

| 契约标识 | 操作与预期 | 实测 | 判定 |
| --- | --- | --- | --- |
| TASK_DISPATCH_STALE | 过期分派回执，409 并写对账事件 | 未执行 | 待复跑 |
| TASK_STEP_STALE | 步骤版本失效，409 | 未执行 | 待复跑 |
| COMPACTION_PAIRING_BROKEN | 压缩破坏工具配对，409 | 未执行 | 待复跑 |
| INTEGRATION_PATH_FORBIDDEN | 白名单外路径，403 APP_BINDING_DENIED，并配对审计 | S7 的 resume 对外码正确，同 trace 审计未采 | 部分，[场景回执](m5-3-e2e-report.json) |
| MODEL_SWITCH_COMPACTION_FAILED | 模型切换压缩失败专码，契约表 §3 待登记 | 未执行 | 待复跑 |
| SUBAGENT_NO_VALID_CANDIDATE | 任务 FAILED，详情和 TASK_FINISHED 带原因 | 未执行 | 待复跑 |

## 后续批次

| 项目 | 预期 | 本轮状态 |
| --- | --- | --- |
| B-1 / PR-B2 | sgv 三个任务及文件字节数、ETag、SHA-256 校验，附两条拒绝结果 | 未启动。自检仅确认 jar、orekit 和空闲端口 |
| B-2 / ums | 登录出票、三轮对话、SSE 续传、浏览器零错误 | 未启动。身份隧道与测试主体可用；可选提交方未接，按台账不计缺陷 |
| B-3 / PR-B1、PR-C | 构建发布和内部执行；存量升级、回退与再升级 | 两条均未启动 |
| C / PF-01…04 | §7.12 定义的首屏、计步、读链 P95、并发隔离 | 未启动 |
| C / PF-08、PF-09、RV-05 | 模型时延与资源分布；两小时内存观察和 NMT 定性 | 未采样，观察时长为零 |
