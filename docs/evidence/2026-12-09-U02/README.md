# U02 证据索引

- 卡号：U02（engine.tool_call run_id 索引迁移）｜执行日期：2026-12-09
- 基线：分支 `feat/u-batch-20261209` @ `6e711e23`（本卡改动=新迁移 `engine-runtime/src/main/resources/db/migration/V243__tool_call_run_index.sql` 一个文件）
- 迁移内容：`CREATE INDEX IF NOT EXISTS idx_tool_call_run ON engine.tool_call(run_id);`（只增不改，不动表结构与既有约束，不动 V229 的 session_event 索引）

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U02-01 | 路径A 空库初始化：新建 `agent_platform_u01_e2e` 后由引擎服务 Flyway 全量迁移（`select * from engine.flyway_schema_history where version='243'`）；路径B 存量库重放：`psql -d agent_platform_v12 -f engine-runtime/src/main/resources/db/migration/V243__tool_call_run_index.sql` 连续两遍；专用基准库 `agent_platform_u02_index_bench`（12000 行 tool_call）再重放一遍 | `U02-01/u02-idempotent-replay.txt` | 通过：Flyway 空库路径 V243 success=t；存量库与基准库连续重放均幂等（NOTICE already exists, skipping，无报错），索引定义 `CREATE INDEX idx_tool_call_run ON engine.tool_call USING btree (run_id)` 一致 |
| U02-02 | 对含 12000 行 tool_call 的 `agent_platform_u02_index_bench`：DROP INDEX 后 `EXPLAIN (ANALYZE, COSTS OFF)` TraceStore 形状查询（`select ... from engine.tool_call where run_id=(select id from engine.run where public_id='bench-run-7') order by id`），再经 V243 文件重建索引后同查询 | `U02-02/u02-explain-index-scan.txt` | 通过：无索引=Seq Scan（Rows Removed by Filter: 11940）；有索引=Index Scan using idx_tool_call_run（Index Cond: run_id=$0，0.069ms vs 1.035ms） |
| U02-03 | `mvn -pl engine-runtime -am test -Dtest="TracePostgresTest,CrossServiceTraceTest,CompactionStoreTest,SessionStoreContractTest"`（TraceStore 所在 infra 域定向回归；TracePostgresTest 经 Flyway 在 agent_platform_engine_test 校验 V200..V243 全链） | `U02-03/u02-engine-trace-tests.txt` | 通过：35/35 全绿，零新增失败 |

## 回归报告

- `U02-03/u02-engine-trace-tests.txt`（引擎 Trace/Store 定向 35 用例全绿）
- 卡面 U02-03 的"引擎测试套件对照 HEAD 基线零新增失败"全量口径：引擎全量测试较慢，按卡面与任务约定跑 TraceStore 相关小范围，全仓 `scripts/test.ps1` 由主智能体阶段收口统一跑（见遗留声明）

## 遗留与豁免

1. 全仓引擎全量回归由主智能体阶段收口统一执行；本卡留证口径为 TraceStore 所在 infra 域定向 35 用例 + 编译通过（`mvn -pl engine-runtime -am compile`）。
2. 卡面现状锚点漂移说明：卡面"引擎迁移已至 V242__draft_debug_candidate_constraint.sql"与本工作区基线（6e711e23，迁移止于 V240__planned_local_condition.sql）不一致；按编码规范 §5.2 以语义标识定位——V243 序号在两处基线均无占用，直接沿用卡面定稿文件名 `V243__tool_call_run_index.sql`。TraceStore 按 run_id 查询 tool_call 的行号同样漂移（卡面 :395/:1448/:1920/:2060/:2076 → 本基线 :393/:1347/:1809/:1897，另有 ToolCalls/RunAuthorityStore 等同维度查询受益于本索引），语义不变。
3. 取证用基准库 `agent_platform_u02_index_bench`（12000 行合成数据）与 `agent_platform_u01_e2e` 为本泳道创建的专用库，不属仓库迁移目标；存量库 `agent_platform_v12`/`agent_platform_dev_v12` 上 V243 的 Flyway 正式应用将随各自引擎服务下次启动完成（IF NOT EXISTS 保证与手工重放共存）。
