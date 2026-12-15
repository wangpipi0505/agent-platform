# 插件精确版本与执行授权

04 号 §9.1、§9.5、§9.7 及台账 26。预检与新工具调用使用技能域同一解析器。应用工作区就是现有 App，其唯一作用域为已验租户加 `app_code`。目录的 `WORKSPACE` 授予对象保存该 App code，`TENANT` 保存租户编码。 [App 工作区迁移](../app-management/src/main/resources/db/migration/V122__workspace_manifest.sql) · [插件授予迁移](../skill-registry/src/main/resources/db/migration/V321__skill_dual_track_plugins.sql)

## 接口

`POST /internal/plugins/resolve`，服务动作 `plugins.resolve`，成功沿用 `ApiResponse`。

| 输入 | 规则 |
| --- | --- |
| `appCode` | 仅用于核对已验授权工作区 |
| `plugins[]` | 每项为 `{pluginCode,version,pluginVersionId?,manifestDigest?,capabilities[]}` |
| `capabilities[]` | 每项为 `{type:"SKILL",ref:"<skillCode>@<正整数版本>",digest?}` |

App 预检从已有 manifest 的 `SKILL:code@version` 映射成能力元组。可以省略插件数值版本 ID、插件清单摘要及能力摘要，技能服务从精确 `pluginCode + version` 的权威不可变记录取得这些值。传入的值必须与权威记录完全相等。Engine 受理、诊断与执行均传入冻结的数值版本 ID、插件清单摘要及每项能力摘要。缺少冻结证据返回 403，裸技能名拒绝。

成功数据为 `{appCode,plugins[]}`。每个插件对象保留 `pluginCode,version,pluginVersionId,manifestDigest`、`source` 和 `capabilities[]`。

- `source` 为 `{type,packageId,packageVersion,packageVersionId,packageSha256}`，来自持久化的真实来源和能力包绑定。
- `capabilities[]` 每项返回 `{type,ref,digest,skillCode,skillVersion,skillVersionId}`。调用方冻结这些精确记录用于后续受理和调用前复核。插件的 latest 指针与历史版本选择独立。

## 资源授权

- Controller 从 IAM 当前授权取调用方和租户，要求 `target=skill`、`action=plugins.resolve` 及一致的操作根、用户和有效期。
- App 只接受门户发起的同 App `evaluation-publication` 或精确 `evaluation-candidate`。Engine 只接受同 App 精确的 `app-version`，或门户资源清单入口按 App 生成的精确诊断根。受理和执行保持上游固定发布版本。
- 插件、精确插件版本和固定来源必须都有效。能力包来源以 `packageId@packageVersion` 固定，清单摘要按持久化清单复算，能力列表必须与真实 EX-10 绑定的技能版本、行 ID 和摘要逐项对应。演示清单、演示或夹具来源和缺固定版本的能力拒绝解析。
- 对每个实际请求的元组，取该插件版本当前 `GRANTED` 的同租户及同工作区授权能力子集并集，再证明该元组属于不可变清单及已解析能力包。某行被撤销后即失去该行授予的能力；其他仍有效的精确授予继续生效。
- 技能最终按已验租户、精确 code、版本及行 ID 核对。实际存储摘要须与包绑定相等，并能从冻结契约复算。预检只接受当前发布的 TOOL，已冻结的 Engine 请求可按原精确版本继续读取历史 `ARCHIVED` 技能，技能主记录仍须可用。

输入格式错误返回 400 `INVALID_PLUGIN_RESOLVE`。资源范围不匹配返回 403 `AUTHORITY_RESOURCE_MISMATCH`。源、插件或版本停用、授权撤回、越权工作区、能力范围或版本摘要不符时统一返回 403 `PLUGIN_TOOL_NOT_AUTHORIZED`。受理诊断按 04 号 §9.5 映射该明确失败，拒绝未满足的必要插件资源。

每次解析读取新的数据库一致性视图。受理或预检结果只能用于固定版本，执行者在实际派发前重新复核，拒绝时停止出站。已有外部已受理调用继续沿原档案和回执查证，核对入口保留原流程。 [技能域解析实现](../skill-registry/src/main/java/cn/agentplatform/skill/application/PluginResolution.java)
