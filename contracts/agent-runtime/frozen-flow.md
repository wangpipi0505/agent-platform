# 独立运行时执行冻结流程

流程随签名 Bundle 的 `app/definition.json` 交付。发布应用类型为 `FLOW` 时，其 `definition` 沿用平台 [Graph definition v1.0](../graph-definition.schema.json)。

内核在执行前校验 `definitionVersion`、`trigger`、入口、可达节点、条件边、汇合声明、输出映射及 `executionRules`。`cyclesForbidden` 必须为 `true`。流程只读取已冻结的定义和本次执行输入，输入变量沿用 `${input.field}`，各节点结果沿用 `${node_id.output.field}`。取值支持点路径和 `[*]`，缺失返回 JSON null。

| 图能力 | 本机独立内核 |
| --- | --- |
| `START` 与 `END` | 按 Graph 输入声明核验类型和必填项，按冻结的 `outputs` 映射结果。 |
| `CONDITION` 与 `CODE` | 依据冻结的 `branches` 和 `expression` 求值。支持字面量、变量、比较、逻辑、算术、条件表达式和既有的 `isEmpty`、`size`、`toNumber`、`toString`、`contains`。表达式执行器只解释这些运算及受限路径，CODE 节点使用同一解释器。 |
| `SKILL` | 将节点声明的 `skillRef.code/version` 和解析后的参数交给运行时适配器。适配器复核签名技能版本、此次宿主授权和实际写确认。 |
| `LLM` 与 `AGENT` | 运行时根据冻结节点装配模型、提示词和获准工具，使用共用对话端口。AGENT 节点在固定轮次及进入次数预算内启动子执行，包含真实模型→工具→结果→模型循环；LLM 节点使用单次纯模型能力。 |
| `RETRIEVE` | 可选本机只读端口，参数只接收 `query` 和可选的 `limit`，会话作用域取运行中的已核验绑定。缺少本机端口时，在任何节点派发前拒绝。带外部技能或来源引用的检索定义拒绝，端口不具备外部检索能力。 |
| 并行与汇合 | `parallel/maxParallel` 限制运行内的工作线程。ALL 按冻结的跳过策略汇合。ANY 锁定首个成功支路；专属剩余支路可取消，共享支路留给其他消费者。被取消支路的迟到输出无法覆盖获胜结果。 |
| 异常 | 支持 `TERMINATE`、`ERROR_EDGE` 与 `DEFAULT_VALUE`。写入结果未知、授予失效、计划边界错误及本地确认拒绝均中止，避免错误边或默认值掩盖这些状态。 |

平台 Graph v1.0 没有独立 LOOP 节点，图上的回边和循环引用在启动时拒绝。AGENT 的工具循环按图契约在子执行内部发生，独立流程循环需要另行明确 DSL。当前候选对 `CONFIRM`、`ONTOLOGY` 节点、未接线的节点输出合同、图级自动重试和未支持的输入约束给出明确拒绝。工具自己的输入、输出 Schema 与副作用确认仍通过部署适配器单独校验。
