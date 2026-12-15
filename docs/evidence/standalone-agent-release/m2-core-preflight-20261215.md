# M2 共用内核本机对照回执

2026-12-15，Codex 接续 M1 签收提交 `79f02f09706540ca91580f1381672c4cdc33b7b1`。平台行为对照使用 `79f02f09`（包含 `6f787bbc` 和 U 批签认）与提取提交 `dc8c8d63`。`d850ef8a` 增加独立侧调用模型和工具所用的端口。回执范围是台账 06 的本机定向对照。A10 的全平台验收按 12 号台账继续。

## 提取和本机回归

- `agent-execution-core` 进入 Maven reactor。计划修订校验沿用原实现，模型工具轮次及消息投影使用共用规则。会话认领、步骤执行、完成与中断顺序接入现有 `AgentEngine` 旁路。平台业务入口继续由现有运行器装配。独立模型及工具端口使用 `ChatExecution`，适配器负责冻结绑定、鉴别、派发授权及证据存储。
- 同一 WSL 环境分别启动专用 PostgreSQL 16、Redis 和 MinIO。同一批用例包含租约、发布受理、规划与子智能体、工具重复调用与幂等、快照、流式及既有旁路。两份代码各跑 93 项，零失败、异常及跳过。首轮在空引擎库暴露 `model.entry` 迁移缺失；用同一份模型服务的真实迁移准备两侧库后复跑。首轮另外记录一次调度心跳测试的间歇异常，后续两侧该组 25 项均通过。
- 对既有 `AgentEngineShadowTest` 在两份临时源码快照中增加同一脱敏投影。比较事件类型和顺序、工具出站及调用配对、结果、结束原因与输入消费。两份投影的 3 个用例逐项相同，时间戳和运行生成标识只用于关联。整个对照使用确定性模型与工具，实际业务端点调用为零。
- 共用内核 7 项直接测试全通过，覆盖连续同工具同参数的停止判据、调用结果顺序、成功/取消/中断、声明外工具的零派发，以及模型和工具请求先交给事件端口。`node scripts/verify-contracts.mjs` 通过，临时引入 `java.net.http.HttpClient` 的反例被拒绝。

| 黄金用例 | 两侧一致的结果 |
| --- | --- |
| 完成 | `inbox/enqueue → turn/start → request/header → request/context → tool/call → tool/result → request/header → request/context → turn/end → inbox/consume`。唯一技能为 `lookup`，回执后读取到值 `42`，模型终态为 `shadow-done`，输入已消费。 |
| 取消 | `inbox/enqueue → turn/end`，终态 `aborted`，模型及工具出站均为零，保留输入。 |
| 中断 | `inbox/enqueue → turn/start → request/header → request/context → turn/end`，终态 `interrupted`，模型出站失败，技能出站为零，保留输入。 |

Windows 网关按既有测试设置复跑，发布运行 33 项及门户 SSE 38 项全通过。Vitest 808 项通过，3 项既有失败同基线，覆盖两条会话恢复及一条语义挂载。

## 本机外部模型预检

本机模型管理用已有授权的 `deepseek-flash` 连接执行一次管理面模型自检。请求只含探测消息，返回 HTTP 200、`ok=true`、`stage=OK`。独立运行时仍需用 M1 交接包在本机完成实际装配和执行。外部模型地址和凭据由部署侧引用。

全流程本机执行。M1 的双摘要和信任材料见 [交接回执](m1-local-iam-20261215.md)。
