# B2 文档能力包声明与连接解析回执

2026-12-15 执行台账 24 的 App 域。 `platform-docs` 继续使用 EX-10 的 `platform/v1` 声明。唯一的文档路线允许同一批准来源下六项固定同步操作，逐项核对精确接口和发布元数据。生成工具从六份已发布注册元数据出具声明，使用平台自身的摘要规范化及 Schema 校验。

| 范围 | 本机验证 |
| --- | --- |
| Windows 打包和 CLI | JDK 21 的 Maven reactor 17 项通过，失败、异常和跳过为 0。通过实际 App Management 可执行 JAR 加载声明入口。六份测试回执生成 6 项声明。移除任一份时退出码为 2，标准输出 0 字节。 |
| 固定路线与精确合同 | 测试改变目标来源、方法、守卫和写入回执路径，或使用草稿、坏摘要、不同连接修订，均被拒绝。旧普通能力包继续执行同一接口约束。 |
| 真实 PostgreSQL | 在私有回环网络从空库应用迁移，建立并批准连接档案及环境绑定，按技能实际用途授予权限。EX-10 一次写入六项映射并保留准确接口、版本和摘要。撤销 DOCX 写入授权后，下一版本解析拒绝且无部分映射，先前版本回执逐字段一致。 |
| App 回归 | PostgreSQL 16 专用隔离库的 JVM 组共 37 项通过，失败、异常和跳过为 0。原能力包导入 5 项、解析 3 项、创建草稿及发布 3 项、发布事务 19 项全部通过。旧 App 测试切片缺少两个应用装配依赖，旧评测夹具也缺少当前证据结构。补齐测试切片并复用发布事务的候选来源夹具后，按原断言复验。 |
| 发布门槛 | 目录发现、普通 App 发布和 Bundle 试点继续按后续条目验证。本回执的注册元数据为确定性夹具，正式 `platform-docs.json` 需以实际六项普通发布的精确注册元数据生成。正式 IAM 完整链单独留证。 |

## 执行记录

```text
mvn -o -B -ntp -pl app-management -am -Dtest=PlatformDocsDeclarationTest,PlatformDocsBindingServiceTest,CapabilityValuesTest,AppBuiltinSkillsTest,AppAuthorityTransportRouteTest -Dsurefire.failIfNoSpecifiedTests=false package
mvn -o -B -ntp -pl app-management -am -Dtest=PlatformDocsBindingPostgresTest,PlatformDocsBindingServiceTest,PlatformDocsDeclarationTest,CapabilityPackageImportTest,CapabilityPackageBindingTest,CapabilityPackageApplicationsTest,PublishTransactionTest -Dsurefire.failIfNoSpecifiedTests=false test
```

本机 `.local/b2-platform-docs/` 保存 `package.log`、`cli-summary.log`、`pg.log` 和归档起点。路由扫描覆盖 383 个处理器，目录缺失为 0。E2 访问为零。生成与正式导入步骤见 [platform-docs 能力包交付说明](../../../contracts/capability-packages/platform-docs.md)。
