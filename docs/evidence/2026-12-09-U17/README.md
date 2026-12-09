# U17 证据索引（助手用量与速度显示——任务卡用量条 + 会话小计 + 上下文占用%）

- 分支：`feat/u-batch-20261209`；提交：`c5d14201`（前端用量条+会话小计）+ `6670d9d1`（后端 detail.usage 只读聚合）+ U17-b 提交（**投影键名纠偏 + 上下文占用% + 纯函数层**，2026-12-10 E2 只读实测发现首版缺陷后补全）+ 本证据 `docs(evidence)` 提交
- 回归 stamps：`regression.txt`（U17-b+U06-b 后工作树，与提交内容一致）——vue-tsc **0 错误**；vitest **739 例 738 过 1 既有豁免**（唯一失败=`semantic-product-mounts` 环境性豁免：读工作树外 `../ontorepo` 相对路径 ENOENT，U05 基线同败；本卡新增 `tests/u17-usage.test.ts` 4 例全绿）；engine-runtime `mvn -pl engine-runtime -am -DskipTests compile` **BUILD SUCCESS**（仓库 enforcer 要求 JDK [21,22)，本机默认 JDK 17 需显式 `JAVA_HOME=<Adoptium jdk-21.0.12.8>`，注：仅编译验证，E2 重部署时迁移与运行另行把关）

## E2 实测数据形状（2026-12-10，192.168.1.2 ubatch-pg 只读 SELECT——U17-b 的全部依据；本机联调栈已按负责人指令关闭）

| 事实 | 实测 | 影响 |
| --- | --- | --- |
| 回执 usage 键 | `engine.model_invocation.response->'usage'` = `{totalTokens:21103, promptTokens:20079, completionTokens:1024}`（**无 inputTokens/outputTokens**；190 行 invocation/183 有 response） | 首版 SQL 按回执不存在的键求和 → **输入/输出恒为 0**；U17-b 改读 promptTokens/completionTokens |
| 投影别名 | 首版 SQL 别名 `input_tokens`（snake_case），前端契约 `usage.inputTokens`（camelCase）且 api 层无 snake→camel 转换 | 首版即便键名修正，数值也到不了前端（用量条显示 ↑undefined）；U17-b 别名 camelCase 直投，前端零转换 |
| 上下文窗口 | 回执 `actualModel.modelEntryId=13` → `model.entry(id=13, deepseek-flash).context_window=65536`（join 实测 3/3 命中；HEAD 网关仍发 actualModel.modelEntryId，ModelCalls L1487-1489） | U17-b 据此补上下文占用%（判据 U17-01 第四要素）；窗口缺席时不显示占用%（不显示≠0%） |
| engine.task_step | E2 现 schema 无此表（V230 线新增，E2 为旧部署迁移未跑） | 投影以当前线 schema 为准；E2 重部署时 Flyway 自动建表，**非代码缺陷**，如实登记避免误判 |

## 实现锚点

- 后端投影（唯一数据源）：`engine-runtime/src/main/java/cn/agentplatform/engine/application/Tasks.java` detail() usage 块——`task_step.run_id → model_invocation` 按回执键求和 + `left join model.entry`（`actualModel.modelEntryId`）取 `context_window`；SQL 别名 `"inputTokens"/"outputTokens"/"invocations"/"contextWindow"` 直投
- 用量条：`web/webapp/src/cards/TaskCard.vue`（usageText/speedText/ctxText 三段 + 口径 title：token 合计 / 占用%=（输入+输出）÷窗口 / 速度=输出÷任务时长轮询折算）
- 纯函数层：`web/shared/usage-format.ts`（`usageOf` 守卫 / `formatUsageText` / `formatUsageSpeed` / `formatUsageContext`——文案与折算唯一实现）
- 会话小计：`web/webapp/src/AssistantChat.vue`（taskUsage Map 按 taskId 累计 → 页尾 `本次会话 ↑x tk · ↓y tk · N 轮`，`outputTokens>0` 才显示）
- 契约：`web/shared/api-task.ts` TaskRow.usage（camelCase 直投注释）
- 测试：`web/tests/u17-usage.test.ts`（4 组：守卫 / 键名锁定（E2 实测轮 20079/1024 字面量）/ 速度折算 / 上下文占用%）

## 逐判据证据（卡面 §4 五条）

| 编号 | 证据 | 结论 |
| --- | --- | --- |
| U17-01 消息卡四要素 | 用量条三段（token/速度/上下文%）+ 单测锁定口径：E2 实测轮 → `↑20079 tk · ↓1024 tk · ≈32 tk/s · 上下文 32%` | 结构化交付 ✓；**浏览器截图（fixture+真模型各一轮）随负责人阶段三测试补**（栈关闭） |
| U17-02 数字可对账 | 投影/契约/单测同键单源（SQL 别名=前端契约=单测断言字面量）；回执键实测见上表 | 同源口径锁定 ✓；SSE 事件流逐字段对照随阶段测试 |
| U17-03 会话小计 | taskUsage Map 累计（AssistantChat L31-52）；`tasks>0 && outputTokens>0` 才显示 | 实现 ✓；三轮手算对照截图随阶段测试 |
| U17-04 GSA 面板 | TaskCard=webapp 轮次卡承载用量条；toolCalls 透传不回退；投影 SQL 纯只读（无写路径） | ✓ |
| U17-05 回归零新增 | regression.txt：739 例 738 过 1 既有豁免（新增 4 例全绿）；vue-tsc 0；engine 编译 SUCCESS | ✓ |

## 遗留与口径声明

1. **首版缺陷如实登记**：`c5d14201`/`6670d9d1` 两处缺陷（回执键名错位恒 0 + snake/camel 别名脱节）使首版用量条必然失效——由 2026-12-10 E2 只读实测发现，U17-b 修正并以单测锁定键名契约；未经 U17-b 的版本不可作为验收基线。此缺陷在台账 v1.209/记录 166 的交付描述中未被发现，以本记录为准。
2. **浏览器级取证随阶段测试**：本机联调栈已按负责人指令关闭（2026-12-09）——fixture/真模型截图、SSE 事件流逐字段对照、会话小计三轮手算对照随 09 清单 T-U17 七项执行。
3. 上下文占用%分母=`model.entry.context_window`（`actualModel.modelEntryId` 关联）；注册表无该模型或回执缺 actualModel 时不显示占用%。
