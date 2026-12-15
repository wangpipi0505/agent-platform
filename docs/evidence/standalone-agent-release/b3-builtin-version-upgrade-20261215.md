# 内置 DOCX 普通升版与旧版运行回执

本机正式 IAM 使用 `builtin_docx_chat_pilot@1`，正常发布并取得签名 Bundle，发行标识为 `sha256:510fd7f167b02792b0f56002d5fb64907fea36ec52e2df6d75168895a9697792`。随后在同一隔离试点进行技能与目录升版。两次平台运行都使用合成 DOCX。 [CHAT 正式发布](b3-builtin-chat-formal-20261215.md)

| 核对项 | 正式门户与运行结果 |
| --- | --- |
| 升版前的历史基线 | App@1 固定 `doc_docx_read@1`，版本记录 15，契约 SHA-256 `b50f9dc07c54119a7ad6b3a253198ccac5cf62fbcdb9610187809b8a9331ba6b`。确认计划后成功任务 `task-e32421c587ad435d8799`，运行 `r_451258f40d91443ea7294ac4d5ee10cf`，结果事实摘要 `01c42f6069b8bdbb3ff2d1ea95b6d73c9149aa17dc5d337282d43cbdf99e04dc`。执行新增一次真实 DOCX 读。 |
| 普通技能与目录升版 | DOCX v2 的返回契约增加 `blocks.maxItems=100`，贴合已发布服务上限，批准的连接引用保持一致。未预演先发布返回 409。真实合成 DOCX 预演 `docprev_45fea4414adfb972aad47e404e3337ddaea9e470c5755e07cdd00e53e0b9ef5d` 成功，获准外部模型条目 1 选型命中率 1.0。普通发布完成后 v2 记录 17，SHA-256 `ca297f7e8c300f6f3dddcc641d962cd5e820041fbd29898792f468d3ebd06290`。目录通过原接口升为修订 2，重复提交返回同一回执。 |
| 新 App 草稿 | 在同一 App 草稿继续显式绑定 v1 返回 409 `SKILL_VERSION_CONFLICT`，修订与候选摘要维持原值。普通保存 v2 后修订为 6，候选 SHA-256 `dab0a7fb32962a7d0de859c39476e4f56676a966fcc2e8d9408ff391c029f382`。显式 PLAN 与内置来源都指向 v2，内置来源的版本记录与摘要同时匹配目录。 |
| 历史回读 | v1 归档后保留原合同、记录 ID 和 SHA。通过正式任务结果和版本查询得到原冻结 App 快照与原任务事实。App 查询投影的内容校验值仍为 `e7303b3bf1a6286722bdd4e406d9c6175e54de4915783ad8e21a4ee0a83bb3ee`，查阅期间 DOCX 请求增量为 0。 |
| 旧版重新进入正式执行 | 当前目录及新草稿已为 v2 时，仍从已发布 App@1 新建并确认相同 v1 精确目标。任务 `task-bb3f6ab4b25745a4b97c`、运行 `r_b317a0d6839e48c2bae0ea1dcaca3a34` 成功，业务调用回执保留 v1 的注册 ID 和契约 SHA。与前次相同，仅发生一次真实 DOCX 读，随后查阅未增加业务调用。 |

本机原始回执为 `.local/b1/platform-docx/builtin-docx-chat-v1-history.log`、`.local/b1/platform-docx/builtin-docx-chat-v2-upgrade.log` 与 `.local/b1/platform-docx/builtin-docx-chat-v2-draft-v1-run-retest.log`。本次交付保留为 v2 草稿，运行中的 App 发布版本为 @1。
