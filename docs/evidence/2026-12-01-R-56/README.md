# R-56 管理台只读授权 E2 复验

2026-12-01。隔离候选 16210402 使用真实 user-mgmt、authority-service、独立 PostgreSQL 和当前 DeepSeek。应用服务与网关复测时使用补丁 26a499f6。E2 主栈部署 4bd57317。隔离服务和临时凭据已清理，主栈八服务实测健康。[镜像摘要](deployment.json) · [清理核对](cleanup.json)

## 页面与四角色

- ADMIN 15 个原先不可见或数据受阻的页面全部渲染，浏览器录到的 51 个管理数据响应均为 200，覆盖前轮仍有 403 的 12 个页面。
- 四角色菜单在 1440、1024、768 三种宽度保持 20 / 8 / 7 / 0，页面模板集合为 28 / 15 / 10 / 0。BUILDER、OPERATOR、USER 各三条越权深链显示 403。
- 首轮浏览器发现集成控制台的体验读取仍缺授权。补丁按路径中的应用编码校验。ADMIN、BUILDER 读到隔离库中的体验草稿，OPERATOR、USER 和应用编码冲突的请求均 403。无体验条目的 404 仍由原契约处理。

[逐页状态与菜单断言](browser-walk.json) · [36 张截图](browser/) · [四角色会话投影](role-projection-and-write-denials.json)

## 租户、应用范围与审计

- 核对 46 项只读与禁止写入断言。范围内 BUILDER 读自己的应用成功，跨应用、无范围和重复应用参数均拒绝。独立异租户样本对 ADMIN 与 OPERATOR 返回 404。
- 运行、任务和会话诊断只返回本租户的状态、时间、步骤等元数据。ADMIN 和 OPERATOR 通过诊断入口可读，原运行面仍按本人归属拒绝他人请求。应用标识与记录不匹配的三个请求均 403，目标服务登记拒绝日志。
- 数据库查到读取和越权写入 DENIED 审计，均有 traceId。批量 GET 的拒绝不会为调用方授予相邻写路径或主动模型探测能力。

[四角色接口与读取审计](public-read-boundaries.json) · [运行诊断校验](runtime-read-boundaries.json) · [跨租户回执](tenant-boundaries.json) · [写入拒绝审计](role-projection-and-write-denials.json)

## 回归

本地 Java 59/59，包含真 PostgreSQL 角色矩阵和统计读取。前端 641/641、类型检查与生产构建通过。E2 正式 A 批八场景 191/191，断言 ID 和顺序与基准一致。 [测试摘要](local-tests.json) · [A 批逐例](a-batch.json)
