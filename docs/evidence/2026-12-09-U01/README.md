# U01 证据索引

- 卡号：U01（评测判分收敛与列表查询修复）｜执行日期：2026-12-09
- 基线：分支 `feat/u-batch-20261209` @ `6e711e23`（工作区 clean 起步；本卡改动见提交 `U01: 评测判分收敛与列表查询修复`）
- 实测环境：本机 127.0.0.1:25432 PG（主 checkout 初始化的工程专用实例）；E2E 用 U01 专用新库 `agent_platform_u01_e2e`（空库初始化，Flyway V200..V243 全量迁移）；慢模型=scripts/dev-fixture-model.mjs + FIXTURE_DELAY_MS 注入

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U01-01 | 1) `FIXTURE_DELAY_MS=2500 PORT=28410 node scripts/dev-fixture-model.mjs`；2) dev 拓扑（gateway/app/engine/skill/model/monitor，monitor 为本卡构建产物）；3) `node .local/u01-e2e-flow.mjs u01-slow-accept ds-u01-accept-final 1 docs/evidence/2026-12-09-U01/U01-01`（构建候选→发起 2 用例评测→记录首判与终态） | `U01-01/u01-first-judgment.json`、`U01-01/u01-final-report.json`、`U01-01/u01-model-call-timing.txt` | 通过：首判即 ACCEPTED（等待终态后判分，全程无 REJECTED）；两次模型调用 duration 3262/2999ms ≥2s 慢模型窗口；用例 2/2 passed |
| U01-02 | 1) `FIXTURE_DELAY_MS=5000 PORT=28410 node scripts/dev-fixture-model.mjs`；2) monitor 以 `EVALUATION_CASE_WAIT_SECONDS=1` 重启；3) `node .local/u01-e2e-flow.mjs u01-slow-accept ds-u01-timeout-resume 1 docs/evidence/2026-12-09-U01/U01-02`；4) `node .local/u01-e2e-flow.mjs noop noop 1 docs/evidence/2026-12-09-U01/U01-02 er_132f5674-17fb-4b39-98f3-c659dd9fc129`（resume 两次） | `U01-02/u01-first-judgment.json`、`U01-02/u01-final-report.json`、`U01-02/u01-resume-1.json`、`U01-02/u01-resume-2.json`、`U01-02/u01-timeout-db-evidence.txt` | 通过：case-wait-seconds=1s 超时后报告落 RUNNING、completed_at=null；resume 后收敛 ACCEPTED；resume 幂等（两次同 id 同状态同 accepted） |
| U01-03 | `mvn -pl monitor test -Dtest="EvaluationPersistenceTest"`（专测 unknownEngineStateStaysPendingAndResumableInsteadOfRejected：引擎返回集合外状态 SOME_UNKNOWN_STATE） | `U01-03/u01-unknown-state.txt`（运行日志见 `U01-04/u01-guard-tests-run.log`） | 通过：未知状态归 pending，报告 RUNNING 而非 REJECTED，resume 收敛 ACCEPTED |
| U01-04 | `mvn -pl monitor test -Dtest="EvaluationPersistenceTest,...八类"` + 独立 JVM `-Dtest="EvaluationDelegationTest"`（命令全文见日志头） | `U01-04/u01-guard-tests-run.log` | 通过：非原发起人 resume→403（anotherEditorCannotResumeOriginalActorsEvaluation）；IAM 候选绑定准入语义 2/2（EvaluationDelegationTest）；resume 三守卫与报告冻结机制无代码改动（resume()/binding 校验段未触碰） |
| U01-05 | 同上八类一轮（专测 listAssemblesReportsWithBoundedQueryCount：200 份报告 + CountingDataSource 计数） | `U01-05/u01-list-query-count.txt`（运行日志同上） | 通过：list() SQL 条数实测 2（≤5），报告批量 1 条 + 数据集按键聚合 1 条 |
| U01-06 | 八类 monitor 评测相关测试一轮 + EvaluationDelegationTest 一轮（见 U01-04 日志）；全仓 `scripts/test.ps1` 由主智能体阶段收口统一跑 | `U01-06/u01-regression.txt`、`U01-04/u01-guard-tests-run.log` | 通过：55/55 + 2/2 全绿，零新增失败 |

## 回归报告

- `U01-04/u01-guard-tests-run.log`（两轮；第一轮=评测相关八类 55 用例全绿，第二轮=EvaluationDelegationTest 2 用例全绿）

## 遗留与豁免

1. 全仓 `scripts/test.ps1`（含契约校验、五个专用测试库）不在本泳道执行，由主智能体阶段收口统一回归（判据 U01-06 的全仓口径按此豁免，定向口径已留证）。
2. E2E 拓扑为取证专用最小环境（U01 专用新库 + fixture 供应商 + AGENT_DEMO_MODE=true）；monitor 判分/等待语义与生产路径同代码（同 jar），模型端点为本机 fixture，不构成外部真模型指代验收。
3. E2E 复现脚本 `.local/u01-e2e-flow.mjs` 与启动器 `.local/u01-dev-backend.ps1` 位于仓内忽略目录（.local），不入库；复现命令已在判据表内完整给出。
4. 已知坑：EvaluationDelegationTest 会把 ServiceTokens 部署模式注册为 iam 且不可回切，与 dev-hmac 监控用例同 JVM 顺序运行会假红（AssertionServiceTest 类注释同样记载）；证据采用分 JVM 两轮。
