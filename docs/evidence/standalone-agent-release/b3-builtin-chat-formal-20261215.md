# 内置 DOCX CHAT 本机正式评测回执

2026-12-15 在本机独立候选库通过正式门户发布唯一试点 `builtin_docx_chat_pilot@1`，应用版本行 3。正式评测 `er_e5d6e9ed-988d-46b2-86f0-3114712b1218` 为 `ACCEPTED`，修订 5 的候选 SHA-256 为 `fa2233e8107955488085f47175e0752d33a0c0d2a56c522b7ccbf78ccfc6c15a`。DOCX 读、写技能经正常发布和目录登记，原 App 快照冻结了精确 `PLAN` 引用、注册 guard 和 `APP_SELECTED`、`BUILTIN` 两类来源。

| 冻结引用 | 技能版本行 | 合同 SHA-256 |
| --- | ---: | --- |
| `doc_docx_read@1` | 15 | `b50f9dc07c54119a7ad6b3a253198ccac5cf62fbcdb9610187809b8a9331ba6b` |
| `doc_docx_write@1` | 16 | `3bc8168d3deb02251bb24a22677c5565bc0aefd6fed63e352b062f1957564e5f` |

## 已验证的执行边界

Engine `37188c70` 对照冻结的目录版本、技能 ID、摘要、来源和有效状态。加入内置来源的候选摘要与 App 发布侧保持一致。首轮模型组装移除独立 PLAN 元数据，原运行快照继续完整保留。负责本轮验证的 Engine JAR SHA-256 为 `520a4d86733ce7638564a59ed64ec3d779224d896b180ecabeb10960b7031af4`。Graph、模板、冻结模型及首轮 CHAT 定向测试合计 11 项通过。合并打包命令中另选的 4 项能力包数据库测试依赖专库门控，按其独立回执核验。 [CHAT 定向测试](../../../engine-runtime/src/test/java/cn/agentplatform/engine/domain/InitialChatRulesBuiltinTest.java)

| 实际尝试 | 判定与证据 |
| --- | --- |
| `er_fa58be55-1d70-48c4-8e10-1290962b8781` | 首轮组装原有参数白名单阻止了带独立 PLAN 引用的快照。以数据库冻结 JSON 复跑候选摘要、评测来源及 worker 快照校验均通过，初始模型输入和派发事实均未生成 |
| `er_996f8eca-a3bf-4e6e-81e6-75366a2617e2` | 采用修复后 Engine，真实模型材料生成。SQL 核对 `toolDefinitions` 长度为 0，运行快照中两项技能仍在。未分类合成输入被外部端点信任门以 `SYS-EGRESS-4031` 拒绝 |
| `er_30b7b3bc-c65c-42e7-8335-fb8a3d26b6e4` | 合成数据标签声明为 `public`，标签验证通过。非空 `sampling` 对象被模型网关以 `MODEL_REQUEST_OPTION_UNSUPPORTED` 拒绝。草稿改用该模型通道支持的 `params.temperature` |
| `er_5e4903b0-b8d0-4501-b53f-1bdba77567bb` | 修订 4 通过前述两道门。原外部 `deepseek-flash` 条目 1 缺同源精确计量入口，网关返回 `MODEL_TOKENIZER_REQUIRED`。模型调用表对前四次尝试的出站记录为 0 |
| `er_a2dd3b30-a50d-40b1-803b-119b954f7e0e` | 同源计量后的首个正式模型运行已成功返回 `DOCX_READY`，输出契约含 `toolCalls:[]`。原评测夹具将其断言为字段缺失，保留原拒绝记录。新数据集修订改为要求该字段为空数组并要求精确计量 |

## 精确计量与正式发布

本机计量使用 DeepSeek-V4.1-Flash-1214 官方提交 `8108c1f477ea07125394e8be834696f6f9b13cfe` 的 `encoding/encoding.py` 和 `tokenizer.json`，SHA-256 依次为 `bd194ea0bb5f65f0ceb16d9c7264edcc78e7abfee39b3722d943813626c5487f` 与 `c90dfa01249db1be4245780a052ede752e1361c612ac6d08e2bdada7d599476b`。本机以平台现有模型凭据引用、同源回环计量和固定上游 HTTPS 转发，通过门户正常新增模型条目 2。计量只做本地编码和实际请求 SHA-256 核对；文本模式和推理参数在本轮限制为已核实的合成案例形状。 [DeepSeek 当前模型](https://api-docs.deepseek.com/) · [官方固定版编码和 tokenizer](https://huggingface.co/deepseek-ai/DeepSeek-V4.1-Flash-1214/tree/8108c1f477ea07125394e8be834696f6f9b13cfe)

| 校对样本 | 本机计量 | 真实 DeepSeek `usage.prompt_tokens` |
| --- | ---: | ---: |
| DOCX 验收提示 | 69 | 69 |
| 公开合成英文 | 44 | 44 |
| 公开合成中文 | 45 | 45 |

正式评测的成功运行 `r_4fba54efcfb243fda15fee3442954452` 返回 `DOCX_READY`，来源为 `REAL`。只读回核确认一次上游调用、首轮工具集合为空、执行快照两项技能仍在、精确计量和上游报告均为 69。计量清单与模型发送账均固化同一个请求 SHA-256 `56d10820c922ed42472294c45b2c697bbb0dfb2a65f45832638aac1b4e45e9a1`。应用预检通过，正常提交并回读版本 1。该计量回执适用于上述固定模型和已核验的文本请求。离线交付验收另按签名 Bundle 及部署回执登记。

本机脚本 `.local/b1/platform-docx/formal-builtin-docx-chat.py` 执行 `register-meter`、`arrange` 和 `publish`，受限回环服务由同目录 `prepare-builtin-chat-meter.py` 启动。原始索引为 `builtin-docx-chat-engine-model-projection.log`、`builtin-docx-chat-readonly-repro.log`、`builtin-docx-official-tokenizer-calibration.log`、`builtin-docx-chat-local-meter.log`、`builtin-docx-chat-publish-metered-final.log` 和 `builtin-docx-chat-published-pg-proof.log`。评测原始输入和凭据保留在本机私有候选目录。
