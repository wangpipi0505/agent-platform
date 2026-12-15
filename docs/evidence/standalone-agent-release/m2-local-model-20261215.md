# M2 本机模型连接回执

2026-12-15，Codex 在本机执行事项 08。实验使用 [M1 同一签名归档](m1-local-iam-20261215.md)和 [A4b 的本机安装状态](m2-local-install-20261215.md)。独立配置只影响这个安装实例，由本机 CLI 写入，外部推理使用已有授权的 `deepseek-flash`。

| 用例 | 实际结果 |
| --- | --- |
| 两个确定性本机 HTTP 端点 | `RuntimeModelsTest` 验证零、一、两个可选连接，以及保存后重新读取和切换默认。切换后连测由第二个端点实际承接。 |
| 配置失败保留 | 错误凭据返回 `MODEL_AUTH_FAILED`，能力不足返回 `MODEL_CAPABILITY_UNSUPPORTED`。两次都逐字节保留原 `runtime.yaml`。原默认连接可继续通过连测。 |
| 本机独立 CLI 接入外部模型 | `model-apply` 使用实际外部 `deepseek-flash` 完成模型及工具调用能力探测，返回一项 `DeepSeek Flash` 连接，标记为默认。另起本机进程以同一配置执行 `model-check`，返回 `OK`。探测函数只由模型生成，工具出站为零。 |
| 证据边界 | 真实凭据在本机由现有受权凭据库解析后注入子进程。`runtime.yaml`保存引用，显示结果仅含连接 ID、显示名和默认标记。 |

`mvn -o -B -ntp -pl agent-standalone -am package` 实际运行 Bundle 25 项、执行内核 7 项、独立运行时 5 项，全部通过。Windows 下 71 项网关回归全通过。Vitest 811 项中 808 通过，3 项和原基线逐项相同，分别为两条会话恢复及一条语义挂载。真实对话、宿主接入、SSE 和冻结执行继续按 09–10 核验。

[模型连接配置及 CLI 用法](../../../contracts/agent-runtime/model-connections.md)
