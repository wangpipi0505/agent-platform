# 台账 27 内置技能目录技能域回执

2026-12-15，`feature/offline-agent-release-upgrade` 的 `dfa4ad1e` 源码快照叠加本项实现。范围为技能域目录、管理和内部读取控制器、共用来源合并规则及真实 PostgreSQL 升级验证。App 草稿、发布快照与 Engine 新受理联调另取同候选证据。 [目录与合并契约](../../../contracts/builtin-skill-catalog.md)

## 本机验收结果

| 验证 | 准入、输入及实际结果 |
| --- | --- |
| 真实库升级 V901 → V902 | 新建本机专库，使用 PostgreSQL 16.15。先按原链迁移到 V901，再建立原有技能的已发布、归档和草稿版本。升级只应用 V902，比较升级前后版本 ID、版本号、状态、定义 JSON、摘要、语义摘要和发布时间，逐项相同。试点目录初始为空 |
| 试点和目录调整 | 全租户 ADMIN 可登记一个试点 App。普通编辑者、其它租户和第二个 App 不进入目录，非试点查询得空列表。新项要求精确已发布 TOOL，GUIDE、草稿、归档及错摘要拒绝。相同请求返回原回执，两并发请求使用同一修订时只接受一个 |
| 紧急状态及历史版本 | 先停用，再将上版转换为 `ARCHIVED` 并替换当前目录版本。目录仍保持停用，原停用原因和操作人可查。单独批准恢复后才启用新版。旧 pin 仍保留原版本和摘要，重提停用请求得到原审计回执 |
| 共用来源合并 | 6 项通过。验证同版三来源各自保留、不同版本／身份／摘要拒绝、FLOW 节点与独立应用级来源可见性、显式停用与普通禁用留痕、冲突的内置来源拒绝及旧来源回放 |
| 控制器信任边界 | 3 项通过。App 请求的 `platform-build` 根必须匹配已验租户和主体，Engine 的 `app-version` 根必须匹配 App 编码和具体版本。旧式 ADMIN 不能假冒内部服务，管理请求中的额外租户字段遭拒 |
| 路由目录 | 在公共 Authority 路由更新后运行 `node scripts/verify-routes.mjs`。最终目录总计 378 个 handler 和 389 条映射，MISSING 及 PORTAL_SURFACE 均为 0 |

Java 21 Maven reactor 共通过 13 项，包含 4 项 PostgreSQL 测试、6 项来源规则及 3 项控制器。0 失败、0 错误、0 跳过。数据迁移方案以本机现行库只读查询为参考。查询显示最高记录为 V901，并已有 V323、V324 记录，因此新目录迁移排在 V902。现行库未执行本次迁移。

## 复跑

使用当前授权的本机 PostgreSQL 测试凭据。用例只在回环地址新建独立专库，从技能域 V901 原链测起。

```text
mvn -B -pl skill-registry -am test "-Dtest=BuiltinSkillCatalogPostgresTest,BuiltinSkillSourcesTest,BuiltinSkillControllerTest" "-Dsurefire.failIfNoSpecifiedTests=false"
node scripts/verify-routes.mjs
```

这次使用按模块隔离的源码快照，避免共享构建目录残留以前的 V323 预验文件。真实 PostgreSQL 迁移链和并发覆写在专库实测。试点目录按请求启用单个租户和应用，App、Engine 和同源发布进入联合验收。 [迁移](../../../skill-registry/src/main/resources/db/migration/V902__platform_builtin_skill.sql) · [共用合并实现](../../../admin-common/src/main/java/cn/agentplatform/common/BuiltinSkillSources.java)
