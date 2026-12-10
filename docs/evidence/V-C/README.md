# C 范围通用平台复测 · 2026-12-11

本机 local-v12，模型为确定性 fixture。浏览器和数据库均为实际运行。下表明确区分 AP、UM 代测和未复走的 GSA 宿主。不同样本不能拼成同一条 GSA 验收链。

| 编号 | 操作 | 期望 | 实测与证据 |
| --- | --- | --- | --- |
| C-01 | 新建无工具测试应用，修改两次，每次评测后从管理台预检、勾选非生产确认并在弹窗发布 | 报告通过、HTTP 200、提示成功、版本递增 | [首次确认](confirm1.png)和[第二次确认](confirm2.png)，[v1](publish1.json)、[v2](publish2.json) 均 ACCEPTED。[页面一](published1.png)、[页面二](published2.png)及数据库版本一致。保留本机专用样本 |
| C-02 | 签发短票后重复请求 | 只允许一次 | [真实网关、并发与 SDK 记录](../V-C02/README.md)。实际宿主后端使用 POST。测试文档写的 GET 未通过 |
| C-03 | 宿主加载助手、恢复会话 | 按发布版本读取 | [UM 组件复走](../V-C02/README.md)有替代环节。GSA 宿主本轮未复验 |
| C-04 | 两轮询问业务接口接入方式 | 工具、参数、结果和状态可追踪 | [调用 187、189](audit.txt) 均为 ap-list-apps、SUCCEEDED、非模拟工具，参数和结果均为对象。运行编号与下行回执相同 |
| C-05 | 比对页面、任务详情和逐次模型回执 | 四项一致 | [首轮](task1.png)、[次轮](task2.png)、[接口与库](usage-db.json)。每轮 20 输入、232 输出、窗口 32000，显示 1%。任务时长先四舍五入至 6 秒和 7 秒，约 39 和 33 tk/s。会话合计 40/464。此速度含工具及调度耗时，不能当作真实模型吞吐 |
| C-06 | 自批拒绝、独立批准与驳回 | 403、批准继续、驳回不写入 | [此前审批实测](../V-01/live.jsonl)与本轮[事件回读](audit.txt)一致。未重新批准旧单 |
| C-07 | 先登录并取得未用短票，重启本机引擎再读 | 会话和任务稳定，未用票在有效期内首次读取成功 | [前后快照及追踪号](restart.json)。同版引擎 33912 → 51312。首次跨版本尝试摘要不等，未留字段差异，原因未证实。复测固定消息字段顺序，比较序号、角色和内容摘要、版本、轮次及任务状态、水位和用量。仅覆盖已完成任务，恢复分支另见模块测试 |
| C-08 | 回查登录、工具、审批、发布 | 每项有记录 | [查询](audit.sql)与[结果](audit.txt)覆盖后三项。登录见下文。来源分散，未验证同一 GSA 会话全链审计 |

## 修复与复现

B-03 原任务详情缺结束时间，浏览器用查看时刻估算，终态结果会变。现在使用数据库起止时间的 UTC 表示，缺少有效时间时隐藏速度。原始接口摘录见 [task1](task1.json)、[task2](task2.json)。在仓库根使用 PowerShell 7。前两条浏览器脚本分别产生新的本机演示版本和任务，复跑请另设证据目录并复制核对脚本，历史 SQL 中的编号也需按新样本替换。

```powershell
$env:V_SMOKE_DIR="$pwd/docs/evidence/V-C"
node web/tests/v-publish-browser.mjs
node web/tests/v-session-usage-browser.mjs
& docs/evidence/V-C/check-usage.ps1
```

[重启检查](check-restart.ps1)接收 SessionId、TaskId，使用本机测试档案，在同一进程中等待操作者重启 18082，不自行终止服务。原引擎包备份在本机 .local/vc-backup。新包 SHA256 为 7b1c07eeb0f5e0ec09a4ec9481bff18e5fa733c3955ccde3facab2c614375869。按[复建说明](../V-smoke/README.md)仅在临时包补入已应用的 V241、V242，未修改库迁移历史。

C-08 原实现先记登录成功再签发，签发异常时也会留下成功记录。新增用例先复现错误，再将成功记录移至签发之后，关联响应 traceId，不记录口令或令牌。[登录及相邻回归](login.txt)共 46 项通过。

[模块复跑](engine.txt)共 65 项通过，无跳过。首次组合运行缺凭据，补齐后旧测试库又缺 model.entry，且出现交互队列拒绝。新建空白专用 PostgreSQL 库，先对该库执行 model-gateway/src/main/resources/db/migration/V300__models.sql，设置 AGENT_DB_USER、AGENT_DB_PASSWORD、ENGINE_PG_TEST=true 和指向该库的 ENGINE_PG_URL 后重跑。测试会清理测试数据，不能指向联调库。JDK 21 命令如下。

```powershell
mvn -o "-Dmaven.repo.local=$pwd/.tools/m2" -pl engine-runtime,skill-registry,app-management -am test '-Dtest=TasksApiTest,ExecutionRecoveryTest,RecoveryFactExitTest,RunRecoveryCoordinatorTest,AgentReceiptLostRecoveryGateTest,ApprovalPolicyEnforcementTest,BusinessIdempotencyAcrossCallsTest,BusinessIntentMissingValueTest,ChatTurnEventLinkageTest,ChatSessionsTest,EvaluationConversationSessionTest,*RoleModeTest,SkillRulesTest,SkillPrepareExecuteTest,ServiceLifecycleReadGateTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn -o "-Dmaven.repo.local=$pwd/.tools/m2" -pl platform-gateway -am test '-Dtest=LocalAuthenticationTest,LocalLoginLimitTest,PortalSessionDegradeTest,GatewayIamPortalHttpTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

以上是定向回归。历史调用 107 仍为 UNKNOWN，[原因及限制](../V-01/reconciliation-107.md)未消除。未重发、补签或强制改状态。

[现场登录对照](login.json)记录升级后网关返回的追踪号及匹配的成功日志。该行来自本机网关日志，未验证集中审计采集。
