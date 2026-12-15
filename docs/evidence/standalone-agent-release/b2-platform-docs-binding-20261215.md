# B2 文档能力包声明与连接解析回执

2026-12-15 执行台账 24 的 App 域。 `platform-docs` 继续使用 EX-10 的 `platform/v1` 声明。唯一的文档路线允许同一批准来源下六项固定同步操作，逐项核对精确接口和发布元数据。生成工具从六份已发布注册元数据出具声明，使用平台自身的摘要规范化及 Schema 校验。

| 范围 | 本机验证 |
| --- | --- |
| Windows 打包和 CLI | JDK 21 的 Maven reactor 17 项通过，失败、异常和跳过为 0。通过实际 App Management 可执行 JAR 加载声明入口。六份测试回执生成 6 项声明。移除任一份时退出码为 2，标准输出 0 字节。 |
| 固定路线与精确合同 | 测试改变目标来源、方法、守卫和写入回执路径，或使用草稿、坏摘要、不同连接修订，均被拒绝。旧普通能力包继续执行同一接口约束。 |
| 真实 PostgreSQL | 在私有回环网络从空库应用迁移，建立并批准连接档案及环境绑定，按技能实际用途授予权限。EX-10 一次写入六项映射并保留准确接口、版本和摘要。撤销 DOCX 写入授权后，下一版本解析拒绝且无部分映射，先前版本回执逐字段一致。 |
| App 回归 | PostgreSQL 16 专用隔离库的 JVM 组共 37 项通过，失败、异常和跳过为 0。原能力包导入 5 项、解析 3 项、创建草稿及发布 3 项、发布事务 19 项全部通过。旧 App 测试切片缺少两个应用装配依赖，旧评测夹具也缺少当前证据结构。补齐测试切片并复用发布事务的候选来源夹具后，按原断言复验。 |
| 发布门槛 | 目录发现、普通 App 发布和 Bundle 试点继续按后续条目验证。本回执的注册元数据为确定性夹具，正式 `platform-docs.json` 需以实际六项普通发布的精确注册元数据生成。正式 IAM 完整链单独留证。 |

`280c0c3e` 的干净候选通过正式目录启动，发布插件、能力包和运行时 10 项定向测试通过。受控声明导入与重提返回 200，无权会话 403，精确技能未发布 404，未解析直接组装 409，门户票直连技能内部元数据入口被拒。较早的 `47f774d4` 候选缺少插件路由目录，启动完整性门拒绝该制品。

六份正式发布回执中的空鉴权引用在门户响应中显示为 `authConfigured=false`。声明生成器恢复该空值后逐份复算发布摘要，导入和绑定保持由独立正式服务回读注册状态。实际 `platform-docs@1.0.0` 与 `@1.1.0` 均已用六份真实发布回执通过这两步。包版本行 1/3 的每项技能 ID、版本、摘要、用途和共同的连接档案及绑定修订 1 均一致。无正式构建权限的同租户会话导入返回 403。 [六项正式发布](b1-document-formats-20261215.md) · [实际发现批次](b2-capability-package-discovery-local-20261215.md)

## 执行记录

```text
mvn -o -B -ntp -pl app-management -am -Dtest=PlatformDocsDeclarationTest,PlatformDocsBindingServiceTest,CapabilityValuesTest,AppBuiltinSkillsTest,AppAuthorityTransportRouteTest -Dsurefire.failIfNoSpecifiedTests=false package
mvn -o -B -ntp -pl app-management -am -Dtest=PlatformDocsBindingPostgresTest,PlatformDocsBindingServiceTest,PlatformDocsDeclarationTest,CapabilityPackageImportTest,CapabilityPackageBindingTest,CapabilityPackageApplicationsTest,PublishTransactionTest -Dsurefire.failIfNoSpecifiedTests=false test
```

本机 `.local/b2-platform-docs/` 保存 `package.log`、`cli-summary.log`、`pg.log` 和归档起点。路由扫描覆盖 383 个处理器，目录缺失为 0。E2 访问为零。生成与正式导入步骤见 [platform-docs 能力包交付说明](../../../contracts/capability-packages/platform-docs.md)。

## EX-10 正式 IAM 入口

本机 Authority、Gateway、App Management、Skill Registry 和 PostgreSQL 在同一回环隔离环境运行。首轮发现 EX-10 写入口仍要求旧 EDITOR 角色，已改成校验当前门户构建票据和 App 数据库里的租户级 `agent.build`。App 解析或建草稿可经原同根授权调用 `skill.capability-package.metadata.read`。该受限能力只给这两个已有 EX-10 管理动作，技能服务只读取确切、已注册的版本。

通过真实门户登记一份验证用声明，返回包版本行 1，摘要 `5f798f7862a5f30fd32ab4f91d2a89d20f75a073e620d676fdff329f81870d74`。重复登记复用原回执。未获平台构建授权的主体返回 403。解析不存在的精确技能版本经实际 App→Skill 委派返回 404，未解析包创建草稿返回 409。门户票直接调用内部技能版本接口被拒绝。原始回执 `.local/b1/capability-import-iam-revised-receipts.log`，SHA-256 `bca7ab38363baaf902872b0bf8cd2c0dd5e3f35af5e2e0eebcdc918e19fd3bcd`。后续使用六项真实发布的 `platform-docs` 复跑正向解析、建草稿和发布预检。
