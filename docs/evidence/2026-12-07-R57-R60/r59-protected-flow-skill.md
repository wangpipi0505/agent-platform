# R-59 受保护外部 FLOW 技能边界

范围为已发布 FLOW 中的一个固定只读同步 HTTP 技能节点与纯节点。入口仍由外部票据和 `mode=AGENT` 从固定发布快照分派。技能调用需要与受理相同的应用版本根及已持久化的集成任务归属。技能执行与事实读取各用独立的委派动作。调用回读沿用登记、认领、提交和事实回调，所有回调均核对原任务、运行、节点、版本、参数摘要及执行租约。

## 本地证据

2026-12-07 15:03 聚焦回归成功。7 项通过，零失败、零跳过。

```powershell
$env:JAVA_HOME = 'C:/Program Files/Eclipse Adoptium/jdk-21.0.12.8-hotspot'
$env:AGENT_R59_OWNED_DB = 'jdbc:postgresql://127.0.0.1:25459/agent_platform_r59_owned_test'
mvn -o -B '-Dmaven.repo.local=.tools/m2' -pl engine-runtime,skill-registry,authority-service -am '-Dtest=PublishedFlowSkillTest,PublishedFlowSkillPostgresTest,GraphRulesTest,FlowSkillBoundaryTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

- Java 用例核对发布技能标识、数字版本、不可变合同摘要、停用工具、未固定的额外节点，以及针对错误来源、目标和资源根的授权拒绝。
- 技能注册服务用例拒绝写操作、非 HTTP 类型、调试／评测／聊天回执和另附的连接覆盖引用。
- 独立 PostgreSQL 用例使用保留授权夹具，覆盖合法集成来源、等候任务归属、从上游节点物化参数、错误租约、重复登记、回调事实校验与篡改拒绝。

## 现场验证余项

外部受保护 FLOW 的 LLM 节点仍受限。现有受保护模型链面向单节点 CHAT，其 `initialNode`、输入材料和 `finishInitial` 会核对单节点范围并收口整次运行。FLOW 需要针对具体节点的已签输入材料、付费提交与恢复标识、节点级结果提交，以及结构校验和后续分支继续。测试中的引擎授权夹具、受保护只读 HTTP 调用和 E2 的真实模型与技能混合执行应分别核验。
