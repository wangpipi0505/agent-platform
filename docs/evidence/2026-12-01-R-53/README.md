# R-53 独立 SKILL 真实执行与回执

2026-12-01。E2 隔离环境使用真实 user-mgmt、authority-service 和 PostgreSQL。应用评测达到 ACCEPTED，发布预检通过，应用发布 v1。发布快照的 dependencyVersions 固定了技能 r53-public-doc-e2@1、版本 ID 15 和合同 SHA-256。[应用发布及技能版本](publication.json)

## 真实 HTTP 和单次执行

已确认计划按 first → readback → last 顺序启动和完成，三个分派均 DONE，执行子任务 SUCCEEDED。readback 取得 FORMAL、isMock=false 的技能记录，回调 DELIVERED。执行和回读分别使用 authority-service 的 skill.execute、skill.fact.read 委托授权。

两次并发提交和一次终态重放返回同一个子任务。库中只有一个子任务、一条技能执行事实、一份子任务回执。独立文档服务只收到一次 GET。文档服务返回的 54 字节文件 SHA-256 与执行事实相同；子任务结果摘要与回执摘要相同；本人结果端点返回 200。[执行、回读、摘要与幂等回执](successful-receipt.json)

## 样例边界

公开文档在 E2 隔离网络中读取，HTTP 响应从实际文件计算字节数和摘要。技能目录的已发布版本由隔离测试夹具预置，应用的评测、发布预检和发布通过正式接口执行。首次计划漏传已授权且必需的 bizSystemCode，技能返回 NO_PERMISSION，文档服务未收到出站请求。补齐参数后重新发起一项确认计划成功，技能守卫沿用原规则。[失败反例](guard-negative.json)

隔离样例的应用发布授权在取证后撤销。R-22 正式发布门禁保留待核对。
