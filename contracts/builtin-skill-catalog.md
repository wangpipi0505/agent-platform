# 内置技能目录与冻结来源

台账 27 与 13 号 §3。技能域维护本轮试点目录。V902 在既有 V901 之后创建空目录，由有全租户 ADMIN 权限的操作员显式登记一个租户下的一个 App。已验主体提供租户，App 标识取自目录登记和 App 域已受权操作。 [技能域迁移](../skill-registry/src/main/resources/db/migration/V902__platform_builtin_skill.sql)

## 技能域接口

| 方法与路径 | 请求内容 | 响应 |
| --- | --- | --- |
| `PUT /admin/builtin-skills/pilot` | `requestId`、`appCode`、`reason` | 已登记试点的租户、App、登记原因、操作人及时间。重复同一次登记可取回原回执 |
| `GET /admin/builtin-skills` | 无 | `{pilot,entries}`。无本租户试点时 `pilot=null` 且列表为空 |
| `PUT /admin/builtin-skills/{skillCode}` | `requestId`、`expectedRevision`、`skillVersion`、`skillSha256`、`displayOrder`、`reason` | 绑定已发布工具的精确版本和摘要。新项的预期修订为 0，版本替换保留当前紧急状态 |
| `POST /admin/builtin-skills/{skillCode}/emergency` | `requestId`、`expectedRevision`、`action=disable 或 enable`、`reason` | 切换当前目录的紧急状态，修订加一并登记本次操作。启用时复核目录版本仍可用 |
| `GET /internal/skills/builtin?appCode={code}` | 当前请求关联的 App 编码 | `{appCode,entries}`，同试点内含启用和已停用项。其它已授权范围得到空列表 |

`entries` 按 `displayOrder`、`skillCode` 稳定排序。字段为 `skillCode`、`skillVersion`、`skillVersionId`、`skillSha256`、`enabled`、`displayOrder`、`revision`、`reason`、`updatedBy`、`updatedAt`、`emergencyReason`、`emergencyBy`、`emergencyAt`。未执行过紧急变更时，三个紧急字段为空。原技能版本和摘要来自同租户已发布工具记录，目录禁止引用 GUIDE、归档版本、草稿或不同摘要的候选。

更改与审计在同一事务完成，审计保存原样的变更前后状态和已验操作人。并发修订冲突返回 409 `BUILTIN_SKILL_REV_CONFLICT`。同一操作人的同一 `requestId` 和相同输入返回原回执，编号复用且输入或主体不同返回 409 `BUILTIN_REQUEST_CONFLICT`。

## 票据和试点边界

- 正式 IAM 管理路由使用既有 `platform-build` 同根授权。网关转发的动作必须与方法和目录路由一致，技能域在 App 权限系统投影出全租户 ADMIN 后才允许管理。
- App 与 Engine 使用 `skill.builtin.read` 服务动作。App 草稿链先经 App 域核对编辑授权，并使用当前主体的 `platform-build` 根。Engine 使用精确的 `app-version` 根，`appCode` 必须与根资源中的 App 一致。两个调用来源均继续由已验租户和唯一试点 App 限定。
- App 显式停用或恢复由 App 域在专用路由处理。App 持久化 `reason`、`updatedBy` 和 `draftRevision`，随该发布冻结。平台紧急状态仍归技能域，App 恢复前读取并复核目录状态。

## App 与 Engine 共用合并

`BuiltinSkillSources.merge(List<Contribution>)` 接收已经过相应入口验证的来源。 `Pin(skillCode, skillVersion, skillVersionId, skillSha256)` 固定精确版本。 `Origin(kind, visibility, provenance, appDisable)` 保留每份可信来源材料，类别为 `BUILTIN`、`APP_SELECTED`、`CAPABILITY_PACKAGE` 和 `FLOW_NODE`。能力包可保留其原有工具标识、包版本及摘要，节点保留自己的可见性、节点标识和工具档案。 [纯合并实现](../admin-common/src/main/java/cn/agentplatform/common/BuiltinSkillSources.java)

同 code 同版本、同 ID、同摘要合为一项并去除完全相同的来源。任一精确标识不一致返回 409 `SKILL_VERSION_CONFLICT`。合并结果保留首次出现顺序。 `provenance.enabled` 可用于保留普通禁用来源，缺省为启用。内置默认可见性随同版 FLOW 节点声明收敛，节点停用也不会增加应用可见范围。独立声明为应用可见的 App 自选或能力包来源仍保留其权限边界。App 显式停用使该内置来源失去参与装配的资格，留痕仍可追溯。 `guard`、技能原有资格及发布评测由现有链路继续核验。

普通替换只供后续保存和发布使用，新运行继续消费各自发布版本已经冻结的版本及来源。技能普通发布将上版改为 `ARCHIVED` 后，冻结调用仍按既有的精确版本读取和执行。Engine 仅在新运行受理时对冻结内置项读取目录的紧急状态，目录不可证明或读取失败时按受理失败处理。 `emergencyBlocked(frozen, disabledCodes)` 保留原来源并识别须停止装载的技能。已有受理调用用原回执核对，历史回放读取冻结记录。旧应用保留原配置和旧快照形状，只有已保存的试点草稿进入新增内置装配链。
