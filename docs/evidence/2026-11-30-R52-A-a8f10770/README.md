# R-52 与 E2 A 批复跑

2026-11-30，候选 `a8f10770ab40d54dab3cd7f9ae808b449319ac5a`。R-52 达到开发侧待验收条件。A 批八场景 8/8、191/191 通过，全量功能检查在 FT-TSK-04 发现 P1 R-53 后顺序中断，B、C 批未开跑。R-22 发布门禁仍待发布负责人独立核对。[逐例执行表](case-matrix.md)

## R-52

| E2 样本 | 原模型流水 | 门户实测 | 证据 |
| --- | --- | --- | --- |
| 模型网关明确失败 | 一条 `FAILED/SYS-MODEL-503`，受控代理仅对隔离命名空间返回 503 | 执行与轮次均 FAILED，一个 `turn/end`；本人续问受理 200 | [故障与续问](r52-failure.txt) |
| 旧候选已卡住的第二轮 | 一条，原授权在期限内记 `AUTHORITY_DENIED`，同时间窗审计记 `RESUME_ACTION` | 保留原 PG、Redis、IAM 和会话，单独升级隔离引擎后读到第 6 帧 `FAILED/interrupted`，本人在原会话发起第三轮得到 200 | [升级前](follow-facts.txt) · [升级](upgrade-red.txt) · [升级后](continue-red.txt) |
| 已发送期间原授权自然到期 | 对同一 run 核实唯一的 DISPATCHED 记录后暂停隔离引擎 65 秒，模型网关留一条 `FAILED/SYS-MODEL-503` | 恢复后仅一条 `turn/end`，语义 `AUTHORITY_EXPIRED`；本人续问 200 | [过期回执](expiry-sent.txt) |
| 失败后在原会话再次提问 | 成功轮仅一条真实 DeepSeek 流水 | 读到 `assistant/message` 和 `SUCCEEDED/completed`，数据库为 `FINAL_ANSWER` | [同会话成功回执](next-proof.txt) |

授权有效时，正常失败路径会提交运行、节点、尝试和会话终态。授权已拒绝或到期时，`engine.chat_turn_state` 与结束事件给出门户终态，受保护的 `engine.run` 保留最后一次有权提交的状态。升级和到期样本的这一列均为 RUNNING。失败轮次不进入下一轮的成功对话历史。原始授权保留、消费标记、容量上限、拒绝新准入、到期、幂等收尾、存活租约与可重试 IAM 故障边界已做定向回归，共 18 项。[红绿回归](targeted-tests.txt)

## 引擎回归

本地引擎登记 1,224 项。单次 Maven 为 1,156 通过、1 断言失败、64 错误、3 跳过；按既有夹具独立启动后 63/63 通过。调度心跳用例隔离复测通过，发布 FLOW 输出映射在并行夹具期间两次超时，单独运行通过。按每个用例最后一次回执统计为 1,221 通过、3 跳过。 [逐项复验与跳过清单](engine-regression.json)

## S2 确认重放

正式 S2 的 29 个断言全部通过。三个独立计划各自首次确认及同号同参重放均为 200，序号均为 1。[场景报告](m5-3-e2e-report.json) · [独立重放](formal-plan-replay.txt)

在专项隔离库先成功确认，再暂停该库使用的权威服务。重放返回 503 `IAM_AUTHORITY_UNAVAILABLE`，同一 trace `f08876da-32e2-4e6f-a227-0246cfc3c30c` 对应网关 JWKS 读取，2000 ms 期限内未收到 HTTP 响应，记录耗时 2001 ms。恢复权威服务后原请求 200，PG 的确认共 1 行，最小、最大序号均为 1。历史单次 503 缺少对应的请求 trace，现有证据无法追溯该次的具体失败环节。[端到端与数据库对照](s2-boundary.txt)

## A 批及 R-53

八场景的 191 个有序断言标识逐项匹配 R-51 基线，S1/S3/S8 抽样 81/81，追加授权 10/10。FT-SES-02 首次模型流水失败，收到结束帧；独立复跑成功，四帧断点续读与 JSON 事件一致，助手的中文及 emoji 通过 UTF-8 校验。该成功运行的模型用量为输入 53、输出 21 token。[标识核对](assertion-diff.json) · [首跑](formal-ft-session.txt) · [复跑](formal-ft-session-retest.txt) · [模型流水](formal-final-facts.txt)

S2 的已确认修订创建了执行子任务 `task-d663269622d24adea716`。独立新计划也成功固定摘要、确认并创建 `task-be24c0f33db64819aaaa`。两条均含一个合法 MODEL 步骤。分别在受理后 172 秒和 49 秒核查，两个子任务均为 ACCEPTED，各有一条确认、零执行步骤、零分派、零事件。本人从门户读取结果一致。同库普通任务同时存在三条 SUCCEEDED/DONE 分派。FT-PLN-05 的子任务身份和父子关系通过，FT-TSK-04 的实际映射和执行失败。[首次复现](formal-plan-progress.txt) · [独立复现](formal-plan-independent.txt) · [对照读库](plan-verdict.txt)

当前 `Plans.execute` 插入子任务并更新父任务后即返回。R-36 已交付的范围是单步 AGENT；R-53 承接其后续计划执行接线。开发复验需覆盖合法步骤的实际映射和推进、重复执行的幂等性、无效类型的拒绝，并通过真实门户核对终态及回执。

独立环境已撤销临时门户票与目录查询凭据，清理隔离服务、库及凭据文件。E2 主栈八个容器均健康，主库测试任务及临时集成凭据均为 0，发布门禁配置与切换前一致。[候选部署](deploy.txt) · [主栈核对](main-health.txt) · [环境记录](formal-preflight.txt) · [隔离清理](formal-cleanup.txt)
