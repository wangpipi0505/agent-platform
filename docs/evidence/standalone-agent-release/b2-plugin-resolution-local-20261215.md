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

本机 JDK21 合并候选的公共路由 14 项、App 9 项、Engine 3 项、Skill 2 项和 Authority 7 项通过。App 定向覆盖清单匹配、提交复核及能力摘要变化。Engine 定向覆盖旧发布无外部目录依赖、紧急停用以及插件撤权后的调用前拒绝。此处使用受控服务夹具。正式 App 发布至工具真实派发的联合证据仍按 26、28 验收。原始报告 `.local/b1/combined-java-windows-final.log`。
