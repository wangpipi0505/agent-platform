# V-02 角色匹配验收（2026-12-10）

技能和应用守卫支持可选 `rolesMode`。省略时保留原契约，按 all 判断。共同规则在 admin-common 的 RoleGuard。注册、接入复用、发布预检、运行准入、工具筛选、技能执行和回放共用同一解释。手工注册、OpenAPI 导入和聊天应用均可选匹配方式。未改已有技能、角色授予、审批人规则或数据库结构。

|编号|操作|期望|证据|
|---|---|---|---|
|02-1|注册并执行省略、all、any，校验非法枚举、空守卫及属性|旧契约不增字段，非法模式拒绝，角色通过仍须满足属性|SkillRoleModeTest 三项，含 15 组角色及 7 组非法值，SkillRulesTest 六项通过|
|02-2|比较应用与技能的声明，按冻结契约回放|任一入口均须覆盖技能要求，回放与运行一致|PublicationRoleModeTest、AppPublicationRoleModeTest、ReplayRoleModeTest 均通过|
|02-3|恢复向导草稿、预览、提交、导入|保留角色和模式，旧表单不增默认字段|五份 Vitest 共 55 项通过，vue-tsc 退出 0|
|02-4|本机网关对临时无工具应用保存、回读、调试|非法值 400。未声明和 all 各允许双角色及管理员，any 额外允许两种单角色|[脱敏记录](live.json) 含请求 traceId 和运行编号。8 次允许全部 SUCCEEDED，7 次拒绝均 403。临时草稿已删除|

[实测脚本](live.mjs) 仅适用于本机 dev-hmac、local-v12 和 U01 fixture 模型。进程注入本地 AGENT_JWT_SECRET、V02_LOCAL_FIXTURE=1 后执行 `node docs/evidence/V-02/live.mjs`。每组额外持有调试所需 EDITOR。实测验证应用准入，技能执行与回放由 Java 测试覆盖。未将存量 U14 业务技能自动改成任一角色。

## 回归

红灯复现了回放误拒单角色、向导摘要无模式、导入丢模式。JDK 21，仓库根执行以下命令。第二条允许 Maven 继续运行后续模块，逐项核对 Surefire 失败，不能仅凭构建退出码判定。

```powershell
mvn -o "-Dmaven.repo.local=$pwd/.tools/m2" -pl engine-runtime,skill-registry,app-management -am '-Dtest=*RoleModeTest,SkillRulesTest,ReplayScopeTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
mvn -o "-Dmaven.repo.local=$pwd/.tools/m2" -pl app-management -am '-Dtest=cn.agentplatform.app.**.*Test,PublicationRoleModeTest,AuthorityPolicyTest,LocalRunAdvanceAuthorityTest,ServiceTokensDeploymentModeTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dmaven.test.failure.ignore=true' test
cd web
npm test -- tests/openapi-import.test.ts tests/mcp-registration.test.ts tests/process-registration.test.ts tests/dict.test.ts tests/wizard-draft.test.ts
node_modules/.bin/vue-tsc.cmd --noEmit
```

首轮定向 11 项通过，随后新增应用发布预检用例并在第二条命令通过。app-management 当前 344 项，120 通过、224 条件跳过，HEAD 4d808f94 同环境对照 343 项，119 通过、224 跳过。admin-common 初次临时副本全测 414 项有 5 项失败，其中控制器扫描缺少相邻模块。补全模块后在工作树和 HEAD 分别复跑相关类，均为相同 4 个断言失败、1 个错误，新增发布覆盖测试通过。失败方法见 [对照](baseline.json)。未计跳过为通过。

## 本地部署与恢复

18081 原进程 28560 的参数、环境和工作目录保持不变。干净构建首次启动时 Flyway 报历史 V132 缺失，自动回滚并核实网关可读。原运行包、target/classes、分支 wip/r37-20261209-snapshot 的 94c2f445 同名文件完全一致（Git blob d353436397d92d05a7cb7060f2877c551ecc930e）。仅在临时构建 .local/v02-package 补入该历史文件后重新打包，Flyway 正常验证 35 项，未执行迁移或 repair。中间进程 52272，服务日志 .local/v02-service.log。当前分支干净打包对该旧库仍需同版历史迁移，合并归属待单独处理。

如需恢复，核对 18081 进程路径后仅停本工作树 app-management，将 .local/v02-backup/app-management-0.1.0-SNAPSHOT.jar 覆回 app-management/target 同名文件，沿用原 fixture 环境和启动参数。原包 SHA256 为 599628eb577f9fbbdc1c7c00f82e58084109ca63c08af1b7554a0c7d739ebb35，最终包为 37bb998e852ced3e9a2f2a591a8a6613d0ef7b9816c3b83083100cd6c815c592。


中间构建缺少 admin-common 从根目录 contracts 读取的 Goal schema，导致应用发布预检 500。补齐资源并检查嵌套 JAR 后重启，最终 PID 11504。此后 um-assistant v3 发布和体验配置激活均成功。

本机复建时复制当前根 pom、各模块 pom、admin-common 和 app-management 的 src，以及 contracts/semantic-runtime-goal-v1.schema.json 至同结构临时目录。用 Git 对象 94c2f445:app-management/src/main/resources/db/migration/V132__plan_import_receipts.sql 的原始字节补齐临时目录同名文件，校验 SHA256 为 ea7d32fa9d5cc1ec5475bab3246ba5f8fb21232037f2b59d17310bc8d31c31a5。使用 JDK 21 执行 `mvn -o -pl app-management -am -Dmaven.jar.forceCreation=true package`，本地依赖仓库指向原工作树 .tools/m2。确认主包包含历史迁移，嵌套 admin-common 包根包含上述 JSON。原服务停止后才替换 JAR，并用原环境重启。此步骤只适用于已应用该 WIP 迁移的本机 fixture。
