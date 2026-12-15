# B3 内置技能 App 草稿与发布回执

2026-12-15 在 `feature/offline-agent-release-upgrade` 执行台账 27 的 App 草稿和发布侧。从 `e497c44c19671865ab2933d95efaea11fcfe77ba` 归档覆盖 App 变更，补充引用表和跨租户保存断言后从 `8127ab531696077074eefe5009f6dc8493f9a8dd` 重验。在本机 WSL 私有回环命名空间使用独立 PostgreSQL 16.16、Redis、MinIO 和 JDK 21。App 用例执行真实迁移、草稿锁、幂等回执、预检和发布事务，目录、评测与模型用固定本地夹具。前端使用本机 Vitest 和 Vue 类型检查。E2 访问为零。

| 用例范围 | 结果 |
| --- | --- |
| `AppBuiltinDraftPostgresTest` | 5 项通过。创建时注入精确版本，单租户和单 App 限定命中。目录不可用时试点保存回滚，普通应用和其它租户仍可保存且目录读取次数保持不变。普通写入伪造来源返回 400，异版本保存返回 409。 |
| 启停与恢复 | 停用专用入口原子写入草稿修订与操作回执。重试同一请求取得原回执，换主体或参数返回 409。普通升版保留停用原因、人员与原修订，平台紧急停用时 App 恢复被拒。复制出试点范围保留用户所选技能。旧版恢复按当前目录刷新并保留显式停用，原版本快照逐字段相同。 |
| 发布精确清单 | 在固定候选完成评测读取及发布预检后替换目录版本。发布提交仍引用候选原版本，`builtinOrigins` 和 `dependencyVersions.skillRefs` 与评测读取逐字段一致。同版内置和 App 自选合为一个工具，真实 PostgreSQL 持久化一次技能版本引用。旧版显式选择与当前内置版本冲突时恢复回滚。 |
| 合并和内部路由 | `AppBuiltinSkillsTest` 4 项通过，覆盖内置、能力包、流程节点三来源和错摘要拒绝。流程仅有同版节点声明时，内置来源不会抬高工具可见性。 `AppAuthorityTransportRouteTest` 1 项通过，精确带 `appCode` 的目录入口选择独立授权动作，普通技能查询及编码也叫 `builtin` 的普通查询仍选择原元数据动作。 |
| App 回归 | `PublishTransactionTest` 19 项、`EvaluationEnvironmentGateTest` 2 项、`FrozenBundleSourceTest` 15 项通过。以上 JVM 合计 46 项通过，失败、异常和跳过均为 0。 |
| 浏览器客户端代码 | 工作区普通草稿提交和本体配置提交移除服务端来源字段，保留用户配置与能力包关联。4 个 Vitest 文件共 28 项通过，`vue-tsc --noEmit` 通过。快速构建向导原先按显式字段构建请求，纳入回归。 |

## 命令与回执

```text
mvn -o -B -ntp -pl app-management -am -Dtest=AppBuiltinDraftPostgresTest,AppBuiltinSkillsTest,AppAuthorityTransportRouteTest,PublishTransactionTest,EvaluationEnvironmentGateTest,FrozenBundleSourceTest -Dsurefire.failIfNoSpecifiedTests=false test
npm --prefix web run test -- tests/resource-types.test.ts tests/draft-conflict.test.ts tests/u05-config-contract.test.ts tests/quick-build-wizard.test.ts
vue-tsc --noEmit
node scripts/verify-routes.mjs
```

本机 `.local/b3-app-builtin/` 保留归档起点、覆盖文件、启动脚本、`pg.log`、`web-test.log`、`vue-tsc.log` 和 `routes.log`。路由扫描 379 个处理器，目录缺失 0。正式身份走网关的实机回执、运行时紧急状态及离线 Bundle 往返需分别核验。部署配置及字段契约见 [内置技能目录与冻结来源](../../../contracts/builtin-skill-catalog.md)。
