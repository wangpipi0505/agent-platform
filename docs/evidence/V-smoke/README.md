# V 批跨卡走查

| 编号 | 操作 | 期望 | 实测 |
| --- | --- | --- | --- |
| A-03-2 | 点击健康卡 | 搜索框带入编码 | [实际跳转](../V-06/drill.png) |
| A-04-4 | 随机不存在账号连续登录 | 第五次锁定 | [HTTP 和日志](../V-05/live.txt) |
| B-01 | 打开 15174 根路径 | 缺少应用编码指引 | [根页](root.png) |
| B-02/03 | 构建助手发送任务 | 成功，显示输入、输出、速度和窗口比例 | [首轮](task1.png)，未逐帧断言所有过渡态 |
| B-04 | 同一草稿再发任务 | 仅显示一次两轮合计，新会话清空 | [第二轮](task2.png)，40 输入、464 输出 |
| B-05 | 带回草稿 | 目标、AGENT 模式保留 | [回填](reissue.png) |
| B-06 | 普通会话发问并刷新重读 | 实时回复与快照相同 | [重载后的回复](chat.png)，浏览器脚本断言一致 |

在工作树根目录执行以下两条浏览器回归，均退出 0。设置 V_SMOKE_DIR 可另存截图。运行会在本机测试应用产生任务和会话。

    node web/tests/v-session-usage-browser.mjs
    node web/tests/v-chat-browser.mjs

## 发现及修复

- B-04 原组件在消息循环内重复渲染小计，单轮断言得到 2 条。移出循环后又复现空 ID 草稿切换残留 1 条。现按任务去重，切换时清空并忽略旧任务迟到用量。
- B-06 原运行 173 已成功，但会话只有用户消息。普通 CHAT 聚合现在校验租户、主体、应用和预留轮次，在终态事务中写入答复和结束事件。失败轮只写结束事件。既有缺失事件未追补。受保护门户仍使用原授权路径。
- 独立 PostgreSQL 库设置 ENGINE_PG_TEST=true、ENGINE_PG_URL 和测试库账号后执行下列命令。修改前轮次联动 2 失败、1 错误。修改后 9 项通过，无跳过，覆盖成功、失败、重放和评测会话。

    mvn -pl engine-runtime -am test "-Dtest=ChatTurnEventLinkageTest,ChatSessionsTest,EvaluationConversationSessionTest" "-Dsurefire.failIfNoSpecifiedTests=false"

## 本地复建注意

当前联调库比本分支多三项已执行的历史迁移。应用 V132 见 [V-02](../V-02/README.md)。引擎 V241、V242 首次干净打包启动被 Flyway 拒绝，已自动回滚。复建时从原引擎包 BOOT-INF/classes/db/migration 取同版 SQL，与原 target/classes 逐字节核对，仅补入临时打包目录的 src/main/resources/db/migration。保留 contracts/semantic-runtime-goal-v1.schema.json，按原启动环境重启。未修改库历史或关闭校验。两份 SQL 的 SHA-256 分别为 aa25a0d5277c11fde70f329d36af9abfa6f1ad1db4a6ea3334044ce393139f89 和 4fca25347ce278d6940129cf98c88341c148f6a60aace2b785b1a9c15299aa23。

仅记本轮实测，未覆盖的 A、C 判据不据此签认。

复核确认引擎两份迁移也能从 Git 提交 94c2f445 的 engine-runtime/src/main/resources/db/migration 逐字节恢复。按文件名 V241__draft_debug_run_authority.sql 和 V242__draft_debug_candidate_constraint.sql 提取，保留原始字节，核对以上摘要。不要把临时补包当作本分支已合并历史迁移。

## 嵌入运行详情

普通 GET /v1/runs/{id} 在校验运行所属租户与本人后汇总模型回执。窗口按实际模型匹配冻结配置，跨多个模型时不展示单一窗口。开始与结束时间取运行时间戳。受保护 IAM 投影未扩展。新增断言先复现输入用量缺失，再核对用量、时间戳及跨租户、跨主体拒绝。[独立库复跑](postgres.txt)共 9 项通过。真实网关读取 r_14728262ed0940d2a103cc9e4d3f2fe4 返回输入 20、输出 232、调用 2 次、窗口 32000。

旧会话缺失的终态消息未回填。修复后在最终引擎包上再次运行两个浏览器脚本。测试模型仅用于验证字段传递和展示。
