# T-3 主栈复验与四卡执行记录

2026-12-01。候选标签 `e2-candidate-20261201-edaced1b`。E2 主栈由 `4bd57317` 切至 `edaced1b`。R-53 至 R-56 交验收方签认，R-22 正式发布门禁待核对。

## 主栈

开发树、冻结树及远端在构建前同指 edaced1b。使用 JDK 21、Maven 和 Vite 从冻结源码构建，八镜像经本地 Docker 打包并由 E2 加载。逐个核实 revision、创建时间、镜像 ID 和容器配置摘要。网关与前端均使用统一标签。本轮与 4bd57317 间纳入 R-54 流程及 R-56 页面读取变更，部署后逐文件比对静态产物。切换前完成数据库备份并用 pg_restore 列目录，保留原配置与回切脚本。配置基线及业务指针均与切换前一致，原 Compose 基础文件摘要一致。[构建](images.json) · [备份与切换](rollout.txt) · [自检逐项输出](self-check.txt)

八服务健康，五套迁移全成功，app/engine 业务版本 131/240。门户健康与控制台均 200。首次请求 18092 返回连接拒绝，原 Prometheus 容器已退出；恢复原容器后六服务全部 UP。三条集成档案 APPROVED、三条凭据 ACTIVE、三个已发布应用版本指针及候选摘要逐项一致。实际门户会话请求现有 DeepSeek，响应恰为期望的 32 字符，调用流水成功，探针会话票已撤销。主栈真实登录依赖工作机 user-mgmt 与 E2 回环 19070 转发。[门户回执](model-probe.json) · [供应商流水](model-call.txt)

## 同版独立测试库

四角色经真实 user-mgmt 和 authority-service。A 批 8/8、191/191，原断言标识和顺序一致，追加授权反证 10/10。[逐断言](a-batch.json)

- R-53 的公开技能目录「已发布」状态由隔离库准备。应用评测 ACCEPTED，预检通过。发布快照固定版本及摘要。三个步骤按 first → readback → last 完成，子任务 `task-f1efcbc51998496b96be` SUCCEEDED。并发、串行重放复用同一子任务。真实 HTTP 读取 54 字节，文件摘要、执行事实及回执已核对。执行、回读均有真实授权，试验发布决定已撤回。[发布](publication.json) · [成功回执](successful-receipt.json)
- R-54 浏览器计步 a/b/c 为 6/3/7，首次可操作耗时 514.6 ms。本人三项运行读取 200，失败原因 SYS-MODEL-503；他人和跨应用请求各三次 403。[页面计步](pf02.json) · [读取与审计](r54-reads-and-r55-audit.json)
- R-55 显式 DATA 模式下，无决策提交 409，无能力写入 403。有效决策后发布 200，撤销后的下一次提交 409。ACCEPTED 和 REVOKED 均有审计。操作限于本轮隔离测试应用。[门禁请求](release-gate.json)
- R-56 三屏宽菜单 20/8/7/0，可达模板 28/15/10/0，九个越权深链均拒绝。15 个管理员页面采集 65 条管理数据响应，全部 200。46 项 API 断言通过，记录了跨租户和越权拒绝审计。[浏览器](browser-walk.json) · [只读授权](public-read-boundaries.json) · [角色与写入拒绝](role-projection-and-write-denials.json)

## 回归

冻结版 admin-common 运行 412 项，5 项断言失败、1 项错误。基线之外的失败是旧测试要求内部运维总览禁用。按 R-56 和现行调用链，`5ce54836` 仅修测试，精确约束 monitor、engine、GET、delegated、operations.overview 和禁止集成主体。复跑 412 项，407 通过、4 项断言失败、1 项错误，逐项核实与既有红例相符。该补交未改变八个已部署服务的产品源码。前端全套 641/641。[冻结版](admin-common-frozen.json) · [修订后](admin-common-corrected.json) · [前端](web-tests.json)

## C 批本轮读取与并发

每条链预热 20 次后采样 240 次。上轮 task 采用最后一次独立复采，其余采用认证后复采。按 09 §10.2，P95 高于 200 ms 和较前轮上升超过 20% 单列为观察项。

| 读取链 | 非 200 次数 | 本轮 P95（ms） | 上轮 P95（ms） | 上升超过 20% |
| --- | ---: | ---: | ---: | --- |
| sessions | 0 | 203.42 | 183.98 | 否 |
| task | 0 | 136.31 | 125.92 | 否 |
| events | 0 | 130.13 | 125.97 | 否 |
| revision | 0 | 140.35 | 123.28 | 否 |
| memory | 0 | 258.61 | 242.21 | 否 |

并发四组各 25 次，预期本人成功 50、越权拒绝 50，串读 0，其他非预期 0。RV-05 继续采用既有观察记录。[逐样本](performance.json) · [隔离清理](cleanup.txt)
