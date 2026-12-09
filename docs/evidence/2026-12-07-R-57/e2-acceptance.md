# R-57 E2 插件验收

环境为隔离 Compose 项目 **1109-r57-r60-20261207**。网关、签发器、HTTPS 夹具和技能夹具通过该项目的私有网络命名空间通信，夹具容器没有宿主机端口映射。仓库和目录以只读方式提供给 skill-registry。TLS 使用隔离用 localhost 证书，SHA-256 指纹为 4E:4A:1D:D9:92:2F:EB:A5:D3:C0:A0:FB:B3:CC:EA:B9:88:45:E2:B8:A0:AE:3D:A5:94:0A:6D:83:4F:4A:23:5B。能力包以已解析的固定版本种入隔离 PostgreSQL。来源登记、发现、读取、启停、授权、撤销和预检经实际 IAM 网关执行。

| 验收项 | 候选 A 实测 |
| --- | --- |
| PLG-01 | DIRECTORY 2、GIT 3、REGISTRY 4、CAPABILITY_PACKAGE 5 均收到 202，初始发现批次均为 1。最终差异、新版本 DISCOVERED、摘要与固定能力逐项对账通过。Git 工作区里的未入提交变动未纳入目录。能力包精确读取 r57-package@2.3.4。 |
| PLG-02 | 原件重扫三个差异组均为空。目录替换分别产生 r57-added、r57-directory@2.0.0、r57-removed。多项批次中的同号异摘要返回 PLUGIN_VERSION_CONFLICT，前次目录仍可读，同批其他插件未入库。 |
| PLG-03 | 截断清单和 HTTPS 503 均为 PLUGIN_SOURCE_READ_FAILED。并发异请求号分配不同批次，同号同参回原批次，同号异参返回 409。迟到批次为 DISCOVERY_BATCH_STALE。在途停用后重新启用仍拦原批次。故障注入仅作用于对应的隔离发现行，认领代次从 1 变为 2，旧认领者的终态写被拒并有服务审计。 |
| PLG-04 | 未确认差异启用被拒。持精确发现号与摘要可启用，授权与撤销可回读。发布预检的插件子项在授权有效时为 PASS，撤销后以 NO_AUTH 置 BLOCKED。两个请求的整体预检均受 EVALUATION_ENVIRONMENT_BLOCKED 阻断。真实集成任务的技能出站见候选 B 复验。 |
| PLG-05 | ADMIN 管理端通过。BUILDER、OPERATOR 只回读获授权应用的技能能力，未指定工作区、跨工作区和 USER 均受相应入口约束。demo ADMIN 读隔离外租户的已存在来源与版本，目录返回空，发现和授权均返回 404。TOOL/GUIDE 分类与技能统计端点均为 200，引用反查端点均为 403。技能引用候选 B 修复及实际网关复验见下文。 |

关键回执与原始记录见 [首轮网关证据](e2-gateway-results.json)、[接管与复测证据](e2-gateway-followup.json)、[跨租户成功隔离证据](e2-tenant-isolation.json)。首轮使用了被测试签发器限制的租户标识，并错误地从公网关投影读取认领代次。复测以有权访问 demo 的真实票访问已存在的隔离外租户行，认领代次从对应隔离数据库的单条事实读取。

## 真实出站尝试

候选 A 的隔离 PostgreSQL 预置了 r57-precheck-flow@1 的固定发布记录，网关签发集成凭据和短票成功，集成任务请求返回 403 APP_PUBLISHED_HTTP_403。审计可见授权服务放行 app.published.read 和 app.deploy-resource-snapshot.read，随后拒绝 model.deploy-resources.check，原因 INTEGRATION_PATH_FORBIDDEN。该应用的 task、run、tool_call 三类记录计数及夹具技能网络请求次数均为 0。凭据和插件临时授权已通过网关撤销。见 [出站尝试](e2-egress-results.json) 和 [授权审计](e2-egress-audit.txt)。

## 技能引用修复

候选 B 将门户签发的引用读取票绑定到技能编码、租户与用户，同一技能的反向引用可转发到应用服务。应用服务逐项按调用者当前的 agent.view 应用权限投影。真实 Servlet 测试先复现把同一张票用于异码会错误返回 200，修复后同码返回 200，异码和改查询均返回 403。网关回归另有 34 例通过。

~~~powershell
mvn -q -o -pl admin-common,authority-service,app-management,platform-gateway -am '-Dtest=ServiceAuthorizationTest#skillReferencesTicketAllowsOnlyTheSignedSkillAtTheAppReceiver,GatewayPublishedRunProxyTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
~~~


## 候选 B 复验

候选 B 的首个固定技能夹具同时核对了引用与出站。管理员通过技能引用反查取得已发布应用，任务成功受理并登记到精确技能版本。夹具契约的守卫为空，技能按规则以 NO_PERMISSION 拒绝，受控 HTTP 技能线未收到请求。保留首个版本与失败事实，另以显式 AGENT_OPERATOR 守卫创建固定版本重新验收。见 [候选 B 首次执行](e2-egress-b-results.json)。

固定发布 r57-verify-b2-flow@1 选择 r57-bound-verified@1.0.0 与 r57-controlled-read-bound@1。实际集成票经网关受理任务 task-e3519033afe3475d81ff，终态 SUCCEEDED，输出 {"ok":true}，技能版本 ID 20 与固定契约摘要一致，受控 HTTP 服务收到 1 次 GET。两类拥有全局技能管理权限的 ADMIN 和 BUILDER 均可读到这条非空的应用引用。仅拥有指定应用范围的 BUILDER 仍被全局技能管理入口拒绝，其获授权的插件能力回读已在候选 A 验证。

任务 task-37c31fd5c0b04b8db0c5 的 GET 在 16:00:14.759 到达夹具。网关在 16:00:15.179 确认撤销授权，夹具在 16:00:17.260 返回。运行仍按固定版本成功结算。随后新请求得到 422 RESOURCE_NOT_LOADABLE，资源诊断为 PLUGIN / NO_AUTH / PLUGIN_GRANT_REQUIRED，夹具新增出站为 0。先前成功回执的输出、固定版本和终态保持一致。两条成功任务及拒绝回执见 [候选 B 网关和线缆证据](e2-egress-b2-results.json)。

### 停用后拦截至出站前

另建固定应用 r57-verify-b3-flow@1 与独立来源 r57-bound-disable-verified。工作区授权在测试时保持 GRANTED。分别通过管理网关停用插件版本、停用其来源，两次提交都返回 422 RESOURCE_NOT_LOADABLE，资源诊断同为 PLUGIN / DISABLED / PLUGIN_VERSION_DISABLED。两段夹具网络请求增量均为 0。每一轮后恢复原启用状态，并撤销该夹具的临时授权和凭据。见 [停用与零出站证据](e2-egress-disabled-results.json)。

技能目录、插件治理和资产工作台的前端回归共 37 例通过，命令为 npm test -- tests/skill-precheck.test.ts tests/asset-pages.test.ts tests/resource-workbench.test.ts。网关实测覆盖 TOOL/GUIDE 目录、非空应用版本引用及统计接口。整体发布预检的评测环境判据另按评测记录核验。

