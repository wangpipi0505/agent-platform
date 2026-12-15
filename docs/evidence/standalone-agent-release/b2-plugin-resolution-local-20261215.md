# 台账 26 插件解析与授权本机回执

2026-12-15，`feature/offline-agent-release-upgrade` 的 `9d4220a9` 源码快照叠加技能域解析器、控制器及测试。本回执覆盖固定版本、能力包真实绑定形状、当前授权子集及拒绝时出站行为。公共服务票据登记、App 预检和 Engine 正式派发链路另行联调。 [解析契约](../../../contracts/plugin-resolution.md)

## 实测结果

Java 21 Maven reactor 在 D 盘按模块隔离的源码快照运行。测试使用 Windows 本机回环 PostgreSQL 16.15 新建专库 `agent_plugin_26_b839546a2032`，按本仓迁移执行。9 项通过，0 失败、0 异常、0 跳过。

| 验证 | 实际结果 |
| --- | --- |
| 预检绑定与执行复核 | App 使用具体插件版本及 `SKILL:code@version` 对应能力，返回精确插件数值 ID、清单摘要、固定能力包和技能 SHA。改变插件 latest 指针后，Engine 仍按原冻结选择 |
| 请求根、租户与工作区 | 错 App 资源根、普通 runtime 根、跨租户及其它工作区均拒绝。同 App 受权资源清单诊断根通过。控制器要求已验 IAM 上下文，附带租户覆盖字段的请求拒绝 |
| 授权集合 | TENANT 和本工作区的有效授予可共同覆盖各能力。其它工作区的授予不起作用。使用现有 grant 与 revoke 服务建立和撤回真实 PostgreSQL 授予 |
| 本机出站 | 本机回环 HTTP 接收方在授权有效时计数为 1。撤销该工作区写能力后，按同一冻结版本复核返回 403 `PLUGIN_TOOL_NOT_AUTHORIZED`，接收计数保持 1。同租户仍获授权的只读能力继续可解析 |
| 启停与已发布冻结 | 停用来源、插件或版本都拒绝。上版技能归档后，按原冻结精确版本运行复核仍通过，新 App 预检要求版本当前已发布。已有核对入口沿用原回执流程 |
| 版本、摘要与演示隔离 | 缺冻结摘要、伪造插件摘要或技能摘要、清单和授予匹配但包内技能 ID 不符均拒绝。单独存在演示清单标识或演示来源地址均拒绝，裸技能编码拒绝 |

测试数据由项目自拟，使用与真实来源扫描器一致的绑定形状。出站计数来自回环接收方，生产适配器调用及已受理结果查询由联合回执核验。 [专项测试](../../../skill-registry/src/test/java/cn/agentplatform/skill/application/PluginResolutionPostgresTest.java)

## 复跑

使用本机授权的 PostgreSQL 凭据，测试自动新建专库。构建目录只包含技能域、公共模块及 reactor 所需的 POM。

```text
mvn -B -pl skill-registry -am test "-Dtest=PluginResolutionPostgresTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

共享工作区的早期构建分别遇到同步修改中的包名错误和磁盘空间不足。最终回执来自独立模块快照，数据库和 HTTP 接收方均在 Windows 本机回环。

## 发布与运行候选的定向核验

正式门户预检把已选的精确技能和插件授权解析结果记在发布检查中，固化前复核同一版本和能力摘要。既有未采用精确能力的清单引用沿用原机制。运行资源清单对冻结插件逐项读取当前授权，运行端仍使用发布版本自带的技能 pin。内置技能目录的普通升版保持原版本，当前紧急停用阻断新的运行受理。

本机 JDK21 合并候选的公共路由 14 项、App 9 项、Engine 3 项、Skill 2 项和 Authority 7 项通过。App 定向覆盖清单匹配、提交复核及能力摘要变化。Engine 定向覆盖旧发布无外部目录依赖、紧急停用以及插件撤权后的调用前拒绝。此处使用受控服务夹具，原始报告 `.local/b1/combined-java-windows-final.log`。

## 纯工具工作区清单

`e47ea1db` 将服务端和管理端校验对齐到既有 Manifest Schema。只使用文档工具的清单以 `"guideRefs": []` 表达空指导链。字段仍需显式提供，类型需为数组，其中每个引用都要带版本。Windows 回环 PostgreSQL 16.15 专库从空库执行 37 条 App 迁移，`WorkspaceManifestPostgresTest` 6 项通过。管理端 `manifest-panel.test.ts` 12 项通过。测试验证 `platform-docs@1.0.0` 的 `SKILL:doc_docx_read@1` 与空指导链可保存并完整回读，字段缺失或类型不符时不产生新修订。 [清单契约](../../../contracts/manifest.schema.json) · [服务测试](../../../app-management/src/test/java/cn/agentplatform/app/application/WorkspaceManifestPostgresTest.java) · [管理端测试](../../../web/tests/manifest-panel.test.ts)

## 正式 IAM 发布与运行

本机独立网络命名空间内，通过真实 Gateway、IAM、App、Engine、Skill、PostgreSQL、MinIO 和文档服务验证。App JAR SHA-256 为 `53ed435854686771e902ba170f63e38a3c8b135b91aa0f914239660858da64d3`，Engine 使用文档审批候选 `d6b9bc0c`。输入为仓库中的合成 DOCX 金样。能力来自正式发布的六项技能回执和正常发现的 `CAPABILITY_PACKAGE`。两版均无租户级有效授予，试点仅授予单个工作区中的一项精确文档读取能力。 [真实来源发现](b2-capability-package-discovery-local-20261215.md) · [六项技能实测](b1-document-formats-20261215.md)

| 验收场景 | 结果 |
| --- | --- |
| 冻结来源和能力 | `platform_docs_plugin_read_30b29f05@1`，应用版本行 4，候选 SHA-256 `a423fd2418602d6415124d0963702d65a53146d14857f72bb62b09d4c8d55a71`，评测 `er_d1c8a16e-1607-4915-9518-41f46d9d6b17` 为 `ACCEPTED`。预检报告和发布快照的插件 pin 一致 |
| 预检后撤权 | 先获得有效预检，再撤销工作区授权。旧预检提交返回 `PLUGIN_TOOL_NOT_AUTHORIZED`，应用版本尚未创建。新预检返回 `MANIFEST_REF_BLOCKED`，下游新增请求为 0。恢复同范围授权后重新预检和发布成功 |
| 有权运行 | PLAN 执行任务 `task-7881153cd3bc4c7cbced` 成功，调用 14 标记 `FORMAL`、`isMock=false`，返回的文档块与金样逐项一致。文档服务新增 1 次 DOCX 读取 |
| 撤权后重提相同输入 | PLAN 执行任务 `task-c89263c77e7c4122b52e` 的 `STEP_FINISHED` 事件记录 `PLUGIN_TOOL_NOT_AUTHORIZED`。只读数据库复核两任务的固定发布版本、输入摘要、工具策略、技能版本与摘要、精确参数均相同。撤权任务没有附加运行，下游新增请求为 0 |
| 已受理回执及普通升版 | 撤权后直接读取原任务，事实 SHA-256 仍为 `1c8811a206ac5f16402bb8263a70221a7328d7a6af1450bc9b438baec3dbc63c`。经治理正常启用 `platform-docs@1.1.0` 后再次回读，原 App 保持 `1.0.0` 冻结，事实摘要相同，两次回读各自新增下游请求为 0 |

冻结插件 `platform-docs@1.0.0` 的版本行是 2，清单 SHA-256 为 `6ae650b67da9aa5c141ba5f9a5a79f0bd653161fa218594960119d3c032dcb3f`，能力包版本行是 1，能力包 SHA-256 为 `80efb503ca1db24f6669f63975c515c583470e5ccc9cb5e4cdff82a0302c4dc5`。工具 `doc_docx_read@1` 的技能版本行是 15，合同 SHA-256 为 `ef1b0deecd30ad66b2097b90f9de37683b0944692e3770bcf2aa45886079cd49`。本次运行拒绝发生在受理阶段，已登记调用的出站前复核由上面的 Engine 定向用例覆盖。

本机复跑脚本 `.local/b1/platform-docx/formal-plugin-resolution.py` 依次执行 `arrange`、`publish`、`run` 和 `old-after-upgrade`，使用原六格式验证环境的私有门户凭据。原始日志索引为该目录下的 `plugin-resolution-arrange.log`、`plugin-resolution-publish.log`、`plugin-resolution-runtime-receipt.log` 和 `plugin-resolution-upgrade-receipt.log`。拒绝原因为任务事件字段 `data.reasonCode`，以正式任务事件入口回读核验。

04 号 §9.5 的部署资源清单使用集成配置发布摘要。本轮正式运行使用普通 FLOW 发布，专用诊断入口的固定配置发布读取和 `OK/NO_AUTH` 回显仍待对应场景验证。
