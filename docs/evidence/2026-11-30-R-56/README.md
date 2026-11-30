# R-54、R-55、R-56 开发复验

2026-11-30。整套冻结候选 7692d6f8 在 E2 隔离网络运行，使用独立 PostgreSQL、Redis、真实 user-mgmt、现有 authority-service 和 DeepSeek。复验分别替换隔离网关 a3c1829c 和隔离控制台 4cf996bf。E2 主栈仍为 4bd57317。隔离服务、四份临时会话和三把目录测试密钥已清理，核对主栈八服务健康。[部署摘要](deployment.json) · [清理核对](cleanup.json)

## R-54 任务计步

| 场景 | E2 行为 | 计数与上限 |
| --- | --- | --- |
| a | 创建、保存后直达发布预检，真实预检返回缺评测的业务阻断 | 6 / 6 |
| b | 从智能体列表进入工作区、打开运行记录、点击失败运行。应用范围回读 200，页面显示 SYS-MODEL-503，面包屑可一步返回 | 3 / 4 |
| c | 确认登记后直接打开实际草稿详情。登记与详情请求均 200 | 7 / 8 |

旧版可直接进失败详情，但从工作区点击时，未保存守卫在无改动状态也会阻塞导航。切到命名路由并修复守卫后在 E2 重走正式路径。有改动时，取消保留草稿，确认离开后才清除。状态、事件、语义结果三条接口在应用范围内对本人返回 200，六条跨应用或他人请求均 403。[浏览器计步](pf02-e2.json) · [读接口回执](run-reads.json)

## R-55 发布门禁数据化

在隔离 E2 DATA 模式上，应用评测到 ACCEPTED 并通过预检。无授权记录时提交返回 409；BUILDER 签发决策 403；具有发布授权的主体签发后发布 200 并生成 v1；撤销后原请求重放返回 409 REVOKED。签发与撤销均可查审计，已核对迁移 V130。三条真实 PostgreSQL 用例通过。[门禁回执](release-gate.json)

本轮业务放行与 R-22 发布负责人的独立签认分别记录。R-55 待验收，R-22 发布门禁待核对。

## R-56 十二项判据

| 判据 | 结果 | 证据 |
| --- | --- | --- |
| 01 | 四个真实身份的 ADMIN / BUILDER / OPERATOR / USER 页面模板为 28 / 15 / 10 / 0，ADMIN 包含其余集合 | [ADMIN](pages-admin.json) · [BUILDER](pages-builder.json) · [OPERATOR](pages-operator.json) · [USER](pages-user.json) |
| 02 | 三屏均为 20 / 8 / 7 / 0。执行卡逐项标记为 20 条真实菜单、6 条参数页、2 条挂起深链。执行卡总述写 ADMIN 26，判据保留差异 | [菜单渲染](browser.json) |
| 03 | BUILDER 深链落拒绝页；对应授权查询接口 403。此项的拒绝审计仍待逐项关联 | [深链取证](browser.json) · [HTTP 复测](admin-read-boundary.json) |
| 04 | OPERATOR 的技能、模型管理、系统三条深链均拒绝；三条代表性直读 403。资产登记拒绝有审计 | [深链取证](browser.json) · [HTTP 复测](admin-read-boundary.json) |
| 05 | USER 根路径显示无管理台权限，零菜单位，未观察到 404/500；抽查评测和模型 API 均 403 | [深链取证](browser.json) · [HTTP 复测](admin-read-boundary.json) |
| 06 | ADMIN 的 15 个此前不可见页均渲染主结构，12 页还有数据 403，按未满足记录。运行详情、任务和会话仍有应用或所有权限制 | [逐页 HTTP](browser.json) · [HTTP 复测](admin-read-boundary.json) |
| 07 | OPERATOR 登记技能和模型各 403，独立数据库有对应 DENIED 审计 | [写入拒绝与审计](write-denials.json) |
| 08 | BUILDER、OPERATOR、USER 各三条越权深链均显示 403，页面未先渲染数据；各条拒绝审计尚未逐项关联 | [深链取证](browser.json) |
| 09 | 三种宽度均通过菜单和无横向滚动断言，合计 12 组 | [屏宽断言](browser.json) · [截图](browser/) |
| 10 | 业务页面中 read 为 session 的登记数为 0 | [回归摘要](regression.json) |
| 11 | 真 PostgreSQL 二次执行得到相同的 28 行，审计行数保持 46。回滚恢复 10 条旧映射，保留两条拒绝审计 | [回归摘要](regression.json) · [回滚脚本](rollback-v131.sql) |
| 12 | 网关更新后 A 批八场景 191/191，断言顺序与正式基准一致。前端 641/641，Java 定向 66/66。admin-common 全套 411 例，与基线相比保持既有四失败、一错误 | [A 批](r56-a-after-auth-report.json) · [回归摘要](regression.json) |

R56-06 的代表性 16 个 GET 均为 SYS-AUTH-403。页面矩阵和服务路由清单已有登记，门户网关尚未接通这些 GET 的资源绑定与委托动作。运行中心和统计的旧控制器仍按 ADMIN 校验，任务详情仍按本人归属校验。修复时按页面匹配的能力把 GET 接入真实 authority-service，并在目标服务校验租户和应用范围。任务和会话诊断应使用单独的只读视图，继续保留运行面的本人授权。S-6 仍在补测。

评测列表在旧候选里曾对无构建权限的 USER 返回 200。新网关校验当前 agent.build，ADMIN、BUILDER 分别 200，USER、OPERATOR 分别 403。[四角色 API 对照](evaluation-access.json)

## 回归与性能

- A 批八场景 191/191。最初同判据运行出现一次 MODEL_RESULT_UNKNOWN，以新请求复验，首次异常保留证据。[首轮异常](r56-a-exact-report.json) · [复测](r56-a-after-auth-report.json)
- B 批本轮核验真实身份、配置 DeepSeek、发布与用量对账相关链路。外部 SGV 和旧库升级回退沿用上一轮证据范围。
- C 批首屏 516.65 ms。四组并发读取各 25 次，50 次本人读取成功、50 次他人读取拒绝，零串扰。
- C 批两轮各五条读取链，每条 20 个预热、240 个计入样本。首次记忆 P95 250.12 ms；第二轮任务详情 P95 401.71 ms（5 次非 200），记忆 242.21 ms，超过 200 ms 记录线。[首次采样](c-reading-collection.json) · [第二次采样](c-after-auth.json) · [资源快照](c-resources.json)
- 任务详情单项复采 240 次均 200，P95 125.92 ms。前次慢样本与五次非 200 保留；单项复采中未重现，现有采样无法定位原因。[任务详情复采](c-task-isolated-retry.json)
- RV-05 本轮沿用记录项口径。本轮取得资源快照，两小时序列为前轮证据。
