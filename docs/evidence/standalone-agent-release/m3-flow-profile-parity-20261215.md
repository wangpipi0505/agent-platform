# M3 签名 FLOW 测试包双档语义对照

2026-12-15 在本机完成 12 号台账 16 的 A3 流程和能力拒绝子项。WSL 独立网络命名空间只启用回环接口，无 IPv4 或 IPv6 外部路由。lite 启动 SQLite 运行时，full 使用新建的 PostgreSQL 16.16 专用数据库。两档均实际启动同一份 Java 21 CLI，JAR SHA-256 为 `39a2bd3a0c894a0c03bef1ed7c9cd38b76f8b38bb6bd108f0cbc4cc03a98e909`。模型和工具共用回环确定性桩。

沿用 M2 签发的 `flow-fixture` 测试归档。该样例的冻结定义覆盖两个并行 SKILL 节点、CONDITION、AGENT、CODE、会话内 RETRIEVE 和 ALL 汇合。正式发布 CHAT 的双档对照另有回执。两档验包回执均报告以下交付标识。

| 交付标识 | 值 |
| --- | --- |
| `releaseId` | `sha256:72296e94b895777cd30c7587ef6834e974e8a07c4e7a9b90d69e5ceffc125ace` |
| `contentDigest` | `sha256:b82f878ace748a021aee5c3927fcefd9074d4237083bc3d0ce3d792c69e54afa` |
| 归档 SHA-256 | `sha256:8e57500f38fe1f03a9d1d100cfe102796d1d13e058f97a7f49c4f89fd8e09c66` |
| 信任版本 | `1` |

## 实测

| 比较项 | 结果 |
| --- | --- |
| 默认档与显式目标档 | 归档默认声明 lite。lite `install` 返回 `ACTIVE`。同一归档按 full 配置执行 `full prepare` 和 `full check`，依次返回 `PREPARED`、`VERIFIED`，交付标识保持一致，且成功启动执行。 |
| 计划和确认 | 每档两例均进入 `PLAN_READY`，相同输入生成相同计划及计划摘要。另一用户读取计划返回 404，错误计划摘要审批返回 409 `PLAN_DIGEST_MISMATCH`，两档都在授权用户确认前保持工具调用和流程节点派发为零。确认后依次出现相同的 `PLAN_VALIDATED`、`plan/approved` 与流程开始边界。 |
| `score=7` | 两个并行 SKILL 各调用一次，返回 3 与 5，回环并发屏障验证两支均进入。条件选中 AGENT，按顺序请求模型、读取工具并把结果回传模型。子工具返回 8，答案为 `bounded child used local value 8`，CODE 分支跳过，终态均为 `SUCCEEDED`。 |
| `score=1` | 两个并行 SKILL 各调用一次，返回 3 与 5，AGENT 分支跳过。CODE 输出 `skip local child`，子工具和任务模型请求数均为零，终态均为 `SUCCEEDED`。 |
| 节点依赖、会话检索与产物 | 两档按相同依赖检查节点启动和结束，节点类型、跳过和终态逐项一致。每例从自己的会话读取一条相同的用户记录，比较其事件序号、角色与正文。产物下载的 SHA-256 和 ETag 分别匹配本次生成的字节，下载内容等于任务结果 JSON，另一用户下载返回 404。 |
| 事件和 SSE 续读 | 每档从计划就绪游标重连，逐帧对照该档事件分页的序号、类型与负载。`score=7` 为 lite 24 帧、full 26 帧。full 增加两条 `model/connection` 路由观测，其余同一语义事件计数一致。`score=1` 两档均为 22 帧。 |
| full 专属能力拒绝 | 用独立本机信任和签名为同一冻结图另构测试包，声明 full 且要求 `scale.ha`。lite 拒绝安装，稳定错误码为 `BUNDLE_CAPABILITY_UNSUPPORTED`，未创建活动指针。full 使用同一目标归档正确准备并通过数据库复核。该用例验证签名包的能力门槛，启动和多实例接管另有专项证据。 |

原包配置计划模式为 `confirm`，已签名工具为只读 `flow-probe@1`。事务写确认和结果未知沿用专项回执。此图的循环证据是 AGENT 内部受限的模型与工具循环。Graph v1.0 冻结契约要求 `cyclesForbidden: true`，独立 LOOP、回边及尚未接通的节点见[冻结流程支持范围](../../../contracts/agent-runtime/frozen-flow.md)。

full 专属能力样包的 `releaseId` 为 `sha256:8996716bbe13e8ca3b250727ad6d4047af1d6c36dca4d3718cf6a05d8088295d`，归档 SHA-256 为 `sha256:a9bdc495f585f029be1da101dfd36df598f042f2848fa4e61ddf67327da654eb`。它和前述样包的应用内容摘要相同，签名交付另有标识。

## 复跑

在隔离的本机网络中启动 PostgreSQL 16 并创建专用 `full_flow`、`full_only` 两库，归属非超管角色 `full_flow`。测试进程通过 `A3_FLOW_PG_PASSWORD` 引用该角色凭据。传入 M2 签名目录、另外签发的 full 专属能力样包和同一个 CLI JAR。

```sh
python3 -B scripts/acceptance/verify-standalone-flow-profiles.py \
  --fixture /path/to/signed-flow-assets \
  --full-only /path/to/full-only-flow-delivery \
  --jar /path/to/agent-standalone-cli.jar \
  --work /path/to/empty-proof-directory --pg-port 55496
```

复跑脚本输出每档的回执和语义记录，并将完整版分别写为 `lite.json`、`full.json`。本机保留 `.local/m3/a3-flow/run.log`，通过的原始记录包括四次模型连测、四次任务执行、两档 SSE 回放和能力拒绝。脚本位置为[流程双档验收](../../../scripts/acceptance/verify-standalone-flow-profiles.py)。
