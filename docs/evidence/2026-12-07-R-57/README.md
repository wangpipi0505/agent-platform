# R-57 插件来源与运行授权

基线 `upgrade/20261103@c4eab377`。本记录对应 1109 接口稿 §9.1、数据库稿 §8、测试细则 §12。首轮登记 D1–D3 契约核对和本地红灯。

## F-03 与 F-04 迁移及发现回执

- 保留已发布 V321。`skill V324__plugin_source_receipts.sql` 增加 `skill.plugin_source.secret_ref text NULL`，沿用 `SecretVault` 的租户绑定解析。字段回读省略，历史行允许空。V323 归 R-58。
- 新增 `skill.plugin_request_receipt`。`tenant_id varchar(128)`、`principal_id varchar(128)`、`operation varchar(32)`、`request_id varchar(128)` 为主键。保存 `request_digest char(64)`、`response jsonb`、`created_at timestamptz`，记录操作原因和追踪号。来源动作另记 `source_id bigint`；发现动作另记 `discovery_id varchar(64)` 和 `batch_no bigint`，其中来源和发现号各有现有表外键。按 `(tenant_id,source_id,batch_no)` 建发现查询索引。
- 请求争用、来源行锁、批次分配、QUEUED 任务与回执写入处于同一事务。POST 重放返回原 HTTP 202、原发现号和批次。相同作用域请求号的异参返回 409 `REQUEST_REPLAY`。查询时从 `skill.plugin_discovery` 读实时状态、时间、脱敏失败原因和差异，保持该表现有的批次、认领、租约及终态规则。
- 停用递增 `plugin_source.revision`，受理写入 `plugin_discovery.source_revision`，提交时核对修订。来源在原批次扫描过程中停用后又启用，原批次仍不可发布。

## F-07 网关与授权条目

`Routes.java` 已将 `/admin/plugin-sources` 和 `/admin/plugins` 两个前缀转交 skill。资源目录 `admin-common/src/main/resources/agent-service-authority.json` 在现有插件治理条目附近补下列方法，应沿用各服务的签发与拒绝测试。

| 方法与路径 | 调用方 → 目标 | action | 最小核验 |
| --- | --- | --- | --- |
| `POST /admin/plugin-sources/{id}/enable` | gateway → skill | `proxy.skill.post.PluginGovernanceController.enableSource` | ADMIN 200，其他角色及越租户拒绝 |
| `POST /admin/plugin-sources/{id}/disable` | gateway → skill | `proxy.skill.post.PluginGovernanceController.disableSource` | ADMIN 200，停用后触发返回 409，在途批次无法发布 |
| `GET /admin/plugins/{versionId}/grants` | gateway → skill | `proxy.skill.get.PluginGovernanceController.listGrants` | ADMIN 读租户范围，BUILDER、OPERATOR 仅读其授权工作区能力，USER、SERVICE 拒绝 |
| `GET /internal/capability-packages/{packageId}/plugin-source?version=&tenant=` | skill → app | `capability-packages.plugin-source.read` | 工作负载票的资源摘要绑定已受理任务租户、包标识和版本；仅回读已解析绑定。门户、外部短票和跨租户拒绝 |
| `POST /internal/plugins/resolve` | app 或 engine → skill | `plugins.resolve` | 对同一固定版本和工作区复用裁决。外部短票及未登记调用方拒绝 |

能力包复用 V108–V110 的 `app.capability_package_version`。内部插件来源按 `(tenant_id,package_id,package_version)` 查，返回包标识、精确版本、包摘要和已解析的 `{skillCode,version,sha256}` 绑定。缺绑定为扫描失败。门户只读路径的 `appCode` 纳入经过验证的资源签名，由 app 的平台授权行核对。全局 ADMIN 可读租户目录，BUILDER 和 OPERATOR 需要显式提交获准工作区，skill 按该工作区返回能力和授权。

## F-11 发布与运行权威

发布和受理使用 skill-registry 的同一裁决。根据可信 `appCode`、插件编码、版本和能力选择器解析精确目标。目标要同时满足来源、插件及版本状态、版本能力清单和同租户授权。授权集合来自该租户的 TENANT 授权与该工作区的 WORKSPACE 授权；只采用 `GRANTED` 项。租户和主体只取已验服务票。工作区角色读取管理端数据时还受已有 `app_scope` 约束。

| 类型 | 精确目标核验 |
| --- | --- |
| `SKILL` | 同租户已发布 `skill_version`，按 `code@version` 及现有契约摘要核对。已有裸编码引用可凭唯一的发布版本摘要解析，歧义拒绝。 |
| `GUIDE_BUNDLE` | 同样读取固定发布版本，并要求技能为 `kind=GUIDE`。 |
| `MCP_CONNECTION` | 以规范化的 `{connectionCode,revision,transport}` 计算摘要。执行核验可传固定目标 `{code,version,digest}`。基于 R-58 冻结技能的 `mcpBinding` 核对同租户连接、修订、批次、工具及 `schemaDigest` 的精确审核记录。 |

运行材料保留插件来源、精确版本和目标，外发前再核验当前启停和授权。资源受理的 `MISSING/DISABLED/NO_AUTH` 走 `RESOURCE_NOT_LOADABLE`，发布预检给出定位明确的阻断项。撤权、停用或失效时留下可查拒绝且零外发，已受理调用沿用原版本回执，同一步重试和恢复保持原解析并收窄授权。

## 本地输入和外部阻塞

- 本机可用 JDK 21、Maven 3.9.16 和 Git。默认 Maven 所见 JDK 17，执行本模块时设置 JDK 21。
- 初始本机 25432 无监听且未设置 `AGENT_DB_PASSWORD`。后续使用本机隔离 PostgreSQL 16.15 `127.0.0.1:25459`，测试独立数据库，Docker daemon 未启动。
- 尚未取得 E2 批准的 HTTPS 清单、可读 Git 仓库及提交、目录样本和已解析的固定能力包引用、所需凭据引用及工作区角色。仓库中没有现成 `plugins.json` 样本；本地回归在运行时构造独立样本。未连接或修改 E2。
- Git 读取批准目录内仓库的固定提交对象，工作副本与默认分支状态不参与读取。通用后端 Dockerfile 仅在构建 skill-registry 时补装 Git。部署侧须提供批准的只读仓库挂载、目录根与 HTTPS 清单地址，以及对应租户和凭据范围。

部署配置 `agent.plugins.directory-root` 对应 `AGENT_PLUGINS_DIRECTORY_ROOT`，`agent.plugins.git-root` 对应 `AGENT_PLUGINS_GIT_ROOT`，两者读取 `<root>/<tenant>/...`。Git 位置使用 `repo-dir#<完整提交摘要>`。`agent.plugins.registry-endpoints` 对应 `AGENT_PLUGINS_REGISTRY_ENDPOINTS`，内容为按租户映射到精确 HTTPS 清单地址数组的 JSON 对象。仓库和目录予以只读挂载，能力包使用已登记的 `packageId@packageVersion`。

## 红灯记录

2026-12-07 14:05:55 CST，JDK 21 执行：

```powershell
$env:JAVA_HOME='C:/Program Files/Eclipse Adoptium/jdk-21.0.12.8-hotspot'
mvn -o -pl skill-registry -am '-Dtest=PluginSourceScannerWiringTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

退出 1，执行 1 例，断言失败 1 例，错误及跳过均为 0。`discoveredPluginComesFromConfiguredDirectory` 期望从配置目录读取 `directory-fact@2.4.1`，生产扫描 bean 实际返回 `demo-7@1.0.0`。

加入批准根目录之外和截断清单两个反例后，以同一命令追加 `-q` 复跑。退出 1，执行 3 例，断言失败 3 例，错误及跳过均为 0。另两例均期望 `PLUGIN_SOURCE_READ_FAILED`，当前演示扫描器均照常返回演示数据。

## 本地复验

在 JDK 21、PostgreSQL 16.15 专用测试实例执行，`AGENT_DB_PASSWORD` 使用隔离测试实例的本地配置。

```powershell
$env:AGENT_PLUGIN_TEST_DB_PORT='25459'
$env:A31_DB_URL='jdbc:postgresql://127.0.0.1:25459/agent_platform_v122_test'
mvn -q -o -pl app-management,skill-registry -am '-Dtest=PluginCapabilityPackageSourceTest,WorkspaceManifestPostgresTest,PluginSourceScannerWiringTest,PluginSourceRemoteWiringTest,PluginGovernanceControllerTest,PluginDiscoveryWiringApiTest,PluginDiscoveryExecutorTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

| 验证 | 通过数 | 事实 |
| --- | ---: | --- |
| `PluginCapabilityPackageSourceTest` | 2 | PostgreSQL 投影固定包版本，拒绝跨租户、异版本、异工作负载及未解析包。平台授权行区分全局 ADMIN 和分域 BUILDER/OPERATOR。 |
| `WorkspaceManifestPostgresTest` | 6 | 预检通过并报告精确插件，授权缺失按原发布门禁阻断。 |
| `PluginSourceScannerWiringTest` | 4 | 实际来源目录、批准根越界、截断文件，以及固定 Git 提交与工作区改动隔离。 |
| `PluginSourceRemoteWiringTest` | 2 | 本地 HTTPS 实际握手与读取，验证跨租户和重定向无额外出站；本地包服务收到固定版查询和测试票。 |
| `PluginGovernanceControllerTest` | 3 | HTTP 信封、202 受理及业务错误投影。 |
| `PluginDiscoveryWiringApiTest` | 6 | Spring 实际 HTTP 与 PostgreSQL，验证排队、接管、同号重放、显式差异确认和授权、撤权。 |
| `PluginDiscoveryExecutorTest` | 12 | 原子认领按实际扫描次数核对，完整批次发布、失败保留旧目录、旧代次保护、停用后重新启用仍拦截旧批次。 |

共 35 例通过，0 失败，0 错误，0 跳过。`web` 中运行 `npm exec --offline -- vue-tsc --noEmit` 与 `npm test -- tests/asset-pages.test.ts`，两条均退出 0，资产页回归 13 例通过。能力包的上游工作负载票在本地 HTTP 测试中使用受控签发器，app 端以当前验签证明形状核对 PostgreSQL 投影。正式 IAM 网关至 app、engine 与 skill 的发布及真实出站联验仍需独立执行。

单独复跑 `PluginCapabilityPackageSourceTest,PluginSourceRemoteWiringTest` 共 4 例通过。`node scripts/verify-routes.mjs` 的缺项和旧项中没有 R-57 端点，脚本全量仍报告 13 项缺项及 18 项旧项，未将其计为整仓路由验证通过。

## 出站复核

引擎的 `ToolCalls` 从已登记运行的持久化 `snapshot.manifest.plugins` 取已选能力，并绑定运行应用编码。客户端提交自报插件上下文无效。已经冻结的技能与插件能力匹配后，引擎可经独立工作负载票查询同一目标的当前授权。技能服务在进入适配器前使用 PostgreSQL 复核固定版本、插件和来源状态及授权子集。等待引擎确认期间撤权，收到确认后再复核并阻断真实出站。无关联的独立技能维持原调用规则。终态结果沿原事实回读。

测试先复现撤权后真实 HTTP 夹具仍被调用，红灯为 `expected: <FAILED> but was: <SUCCEEDED>`，退出 1。调整后分别运行下列测试，均退出 0。

```powershell
$env:AGENT_PLUGIN_EGRESS_DB_URL='jdbc:postgresql://127.0.0.1:25459/agent_platform_r57_egress_test'
mvn -q -o -pl skill-registry -am '-Dtest=SkillExecutionTest#revokedFrozenPluginGrantPreventsNewEgressAndKeepsOriginalReceipt+grantRevokedDuringEngineAcknowledgementNeverReachesAdapter' '-Dsurefire.failIfNoSpecifiedTests=false' test
mvn -q -o -pl engine-runtime -am '-Dtest=PluginDispatchGuardTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

两条技能测试验证撤权后新增请求为零、撤权前历史成功仍可读、独立技能仍可执行，并单独验证引擎确认窗口内撤权时真实请求数为零。引擎测试使用真实回环 HTTP，核对工作负载票计算的资源摘要绑定精确目标和已选插件版本，并验证其他独立技能不触发插件查询。

## Git 运行镜像

本机用同一已钉住 Maven 和 Temurin 21 JRE 基础镜像构建 `agent-platform-r57-local/skill-git:check` 与 `agent-platform-r57-local/app-no-git:check`。两次构建均退出 0。使用 `docker run --rm --network none` 核对，skill-registry 在 UID 10001 下返回 `git version 2.53.0`，app-management 在同一 UID 下确认无 Git。镜像标识分别为 `sha256:0a18236bd6fa91097fda6c6fc801ab2f87ff79118916ef45c9c0681e04dca6e5` 与 `sha256:89211b232eef1aa1480f43c569e3e866a568462b77c0c7343060dd5e0d2ac12b`。这些镜像用于核验 Dockerfile 的依赖裁剪，未部署到 E2。

另在禁网容器中创建 root 所有的临时仓库。UID 10001 直接读取因所有权检查被拒，使用该仓库的精确 `safe.directory` 参数后，成功按固定提交读回 `{"plugins":[]}`。扫描器在租户批准根目录核验完成后才为这个仓库设置该参数。

## E2 隔离验收

见 [E2 候选验收](e2-acceptance.md)，含四类真实来源、网关回执、失败边界及出站受阻的事实。
