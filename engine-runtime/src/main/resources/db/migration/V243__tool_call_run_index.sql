-- U02（台账 v1.185）：为 engine.tool_call 补 run_id 单列索引，消除 TraceStore/ToolCalls
-- 按 run_id 查询调用记录在大表上的顺序扫描风险（PG 外键不自动建索引）。
-- 只增不改：不动表结构与既有约束（idempotency_key UNIQUE、UNIQUE(node_instance_id,call_seq)），
-- 不动 V229 的 session_event 索引；幂等可重放（IF NOT EXISTS）。
CREATE INDEX IF NOT EXISTS idx_tool_call_run ON engine.tool_call(run_id);
