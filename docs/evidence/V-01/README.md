# V-01 单步意图审批验收（2026-12-10）

本机 U01 联调库，租户 local-v12，模型使用本地 fixture。构建助手 v6 已发布并绑定 8 个工具。四个功能技能均声明副作用、管理员确认和单步意图，客户端每轮传入独立的 `inputs.intent`，同一轮重试应沿用原标识。直接调用会话接口的其他客户端也须提供此字段才能执行写技能。只读对话仍可省略。

|编号|操作|期望|证据与实测|
|---|---|---|---|
|01|注册单步写技能，分别测试默认模式、显式单步、两段和旧协议|单步不调用预演，意图只取冻结输入，缺失拒绝，重复授权被阻断|[后端](backend.txt) 中 BusinessIdempotencyAcrossCallsTest、BusinessIntentMissingValueTest、SkillPrepareExecuteTest 通过。修改前分别复现模式拒绝与未传授权键|
|02|查看确认卡并提交决定|区分单步和预演，显示意图标识、技能和调用参数，保留高风险双人确认|[前端](frontend.txt) 25 项通过，vue-tsc 无错误。新增意图、轮次和真实 API 断言在实现前均失败。[浏览器确认卡](approval-card.png) 已走查|
|03|以 OPERATOR 调服务管理入口|列表、详情按既有读门放行，管理员专用入口全部拒绝|ServiceLifecycleReadGateTest 通过。逐项核对源码共 10 个入口，2 个读面，8 个 admin() 调用，覆盖创建、修改、删除、启停、重启、健康检查、日志|
|04|运行种子并重复执行|四项写技能通过受控连接、选型和发布，应用通过评测与发布，重跑不升版|[发布摘录](publish.txt) 记录两项创建技能 v3、连接测试和预检 v2、应用 v6 及重复执行结果|
|05|BUILDER 发起，尝试自批，再由不同 ADMIN 批准或拒绝|自批 403，批准后技能草稿可查，拒绝后对应应用 404|[实测](live.jsonl) 对实际冻结参数中的资源编码核验。调用 125、165 成功，127、167 拒绝且运行终态 FAILED|
|06|拒绝最后一个节点后重新调度|无 READY 节点也能聚合拒绝终态|[调度回归](scheduler.txt)。原实现认领返回空，改后通过，历史悬挂运行 81、85 亦自然聚合为 FAILED|
|07|用真实管理台确认中心打开待办、核对意图并拒绝|列表和决定均走真实 API，决定绑定所见摘要|Playwright 在 15173 以本地开发身份查看操作确认。GET /admin/approvals 与 POST /admin/approvals/r_1eeadf1bfd38421090c8e55c70162450/306 均 200，节点 306 拒绝后运行 FAILED，语义 APPROVAL_REJECTED|
|08|向审批参数嵌套测试口令、请求头及含凭据的地址|返回副本隐藏敏感值，原始摘要仍可核验|BusinessIdempotencyAcrossCallsTest 新增脱敏用例后 5 项通过。部署后调用 170 的假标记在审批列表不可见，原摘要提交拒绝成功。覆盖常见凭据字段、命名请求头和已识别的凭据文本，无法识别所有自由文本秘密，仍应只传凭据引用|
|09|重启 fixture 后通过会话触发连接测试并批准|机器人不提权即可测试无凭据探针|调用 156 及内层 158 均 SUCCEEDED，内层运行 `r_84501153e3624322a58996974882b366`|

## 复现

从工程根目录执行。Java 21，使用本机 Maven 缓存时可附加 `-o "-Dmaven.repo.local=$pwd/.tools/m2"`。配置测试库账号及 `AGENT_DB_PASSWORD`、`ENGINE_PG_TEST=true`，第一组的 `ENGINE_PG_URL` 和 `SKILL_PG_URL` 指向独立 PostgreSQL 测试库。第二组应将 `ENGINE_PG_URL` 指向另一空测试库，因为调度器扫描全库。混用第一组残留的可调度调用时有 3 项断言失败、5 项异常，隔离后重跑。

```powershell
mvn -pl engine-runtime,skill-registry -am test "-Dtest=BusinessIdempotencyAcrossCallsTest,BusinessIntentMissingValueTest,SkillPrepareExecuteTest,ServiceLifecycleReadGateTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -pl engine-runtime -am test "-Dtest=RunSchedulerPostgresTest,RunSchedulerReviewPostgresTest" "-Dsurefire.failIfNoSpecifiedTests=false"
cd web
npx vitest run tests/approval.test.ts tests/build-assistant.test.ts tests/live-approval-api.test.ts tests/asset-pages.test.ts
npx vue-tsc --noEmit
cd ..
node scripts/seed-build-assistant.mjs
node scripts/verify-build-assistant-approval.mjs
```

最后两条仅在本地开发栈执行，使用 dev-hmac、18080 网关及 U12 fixture。种子通过正常门禁发布并保留探针草稿，验证脚本会创建一条技能草稿。原连接测试探针对带凭据技能操作时按设计返回 403，现使用无凭据的只读网关健康探针草稿，机器人权限未提升。本机已重启 fixture 并验证。

## 联调遗留

首次预检探针遇到应用服务包缺少 Goal schema，HTTP 500 使受控调用 107 留在 WAITING_EXTERNAL 所属运行（`r_1532e8bda24946d98a6c5c31a06a12d9`）。应用服务修复后独立探针通过。[独立核对](reconciliation-107.md) 表明报告未写入，正常接口没有可采纳的终态事实，未改库覆盖未知结果。此次测试覆盖本卡相关路径，不代表全部模块回归。
