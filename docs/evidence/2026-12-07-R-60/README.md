# R-60 发布资源快照与轻量运行时

## 本地基线

2026-12-07，工作树 `c4eab377`。使用 JDK 21.0.12、Maven 3.9.16 与本机独立的 PostgreSQL 16.15（`127.0.0.1:25459`）。分别为 app 和 engine 新建 `agent_platform_1109_r60_app_test` 与 `agent_platform_1109_r60_engine_test`，未连接 E2。

```powershell
$env:JAVA_HOME = 'C:/Program Files/Eclipse Adoptium/jdk-21.0.12.8-hotspot'
$env:AGENT_DB_URL = 'jdbc:postgresql://127.0.0.1:25459/agent_platform_1109_r60_app_test'
$env:ENGINE_PG_URL = 'jdbc:postgresql://127.0.0.1:25459/agent_platform_1109_r60_engine_test'
$env:AGENT_DB_USER = 'agent_v12'
$env:AGENT_DB_PASSWORD = 'local-trust-placeholder'
$env:ENGINE_PG_TEST = 'true'
mvn -B -ntp -pl app-management,engine-runtime -am '-Dtest=ConfigReleaseFlowTest,ReleasePinsTest,ResourceManifestTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

`BUILD SUCCESS`。配置发布 8 条、发布固定引用 11 条、原资源清单 6 条通过，合计 25 条，无跳过。原资源清单测试仍断言会话回填和占位启动项，用于记录改动前行为。见 `baseline-resource-tests.log`。

## D1–D3 冻结记录

| 检查 | 取数与判定 |
| --- | --- |
| F-02 参数和失败语义 | 04 §9.5 外部 `appCode`、`releaseDigest` 必填，显式环境须匹配固定绑定。授权后查无发布为 404，已知发布与标识或环境不符为 409，资源不可装载在受理返回 422，权威快照不可用返回 503。 |
| F-05 发布环境 | 复用 `integration_config_release.activation_scope`。精确核对同发布的 `integration_profile_revision.environment`。`environmentBindingRevs` 先投影固定接入档案修订，再投影该发布的精确连接档案和绑定修订。绑定声明来自固定 `connection_profile_refs` 以及同租户的 `environment_binding_revision`。实时批准、授权、可达性作为装载事实查看，始终保留发布修订身份。 |
| F-05 唯一性及历史 | 当前受理同时要求 `ACTIVE`、`integration_config_release_activation` 精确指向选中发布、应用当前版本号及候选摘要相符。诊断可读 `ACTIVE`、`SUPERSEDED`。现有发布规范摘要保留。摘要在同一工作区和环境命中多个身份时拒绝歧义（409），内部接口可用精确 ID 消歧。同租户的其他应用及其他租户的数据不参与选择。 |
| F-05 请求默认发布 | 现行受理请求可以省略发布标识。已授权的 `/internal/apps/{code}/published` 增加可选 `environment` 以返回当次候选对应的当前发布 ID 和摘要，再以该精确引用读取新权威快照。诊断省略环境时取被选中发布的绑定环境。沿用已验票据 `environment` 属性限制环境。 |
| F-07 路由和凭据 | 公共清单沿用 `Routes` 的 engine 路由和 `proxy.engine.get.ResourceManifestController.manifest`，保留 SERVICE 网关拒绝。内部快照 `GET /internal/apps/{code}/deploy-resource-snapshot` 仅登记 engine → app `app.deploy-resource-snapshot.read`。沿用已核验原操作及完全相同的资源根，app 独立比对 appCode 和受理时的固定候选。集成任务只允许已绑定候选的 CREATE 链路到该读操作。 |
| F-13 可用输入 | 本机独立 PostgreSQL 与 JDK 21 已用于基线；Docker Desktop Linux 引擎未运行，最小/完整栈、同一候选的实际镜像、受控模型服务、MinIO 产物及故障样本须由隔离部署提供。RUN-01、RUN-03、RUN-04、RUN-06 的部署判据和 RUN-05 的网关角色判据须以相应实际执行证据核验。 |

发布表、指针和环境列见 `V113__assistant_experience_and_config_release.sql`。不可变绑定修订见 `V111__connection_profiles_and_env_bindings.sql`。发布固定 manifest 配对列和不可变 manifest 表见 `V122__workspace_manifest.sql`。这些映射沿用现有 app 表。

## 本地执行与部署状态

初始红灯为 `ResourceManifestTest#releaseDigestIsRequiredAndUnknownReleaseIsNotAnEmptySuccess`，原实现接受缺失的摘要。见 `red-resource-tests.log`。`retest-engine-skill.log` 的 30 条测试核对了快照错误投影、诊断角色限制、422 资源条目、原有 GUIDE 查询和受信 HTTP 客户端。第一次运行的旧 HTTP 用例缺少隔离 HS256 测试密钥，也测出连接关闭后遗留的 selector。补充测试密钥并关闭归属该客户端的 JDK HTTP 连接后复测通过。见 `green-engine-skill.log` 和 `retest-engine-skill.log`。

`local-regression.log` 记录原配置发布测试夹具发现新 V132 后拒绝在已有 V901 的库中乱序迁移。夹具现沿用 app 的 `out-of-order: true`，并直接报告 Flyway 错误。`local-regression-retest.log` 在新的 `agent_platform_1109_r60_app_final_test` 和本卡独立引擎库通过 57 条，无跳过。网关发布运行原先把资源型 422 输出为 503，见 `red-gateway.log`。修复后被测代理保存安全的资源失败条目，三个网关测试通过，见 `package-and-gateway.log`。后续重新打包时另一张卡尚在编写的测试夹具无法编译，见 `final-gateway-engine-package.log`。当次只应用已通过网关回归的制品和跳过测试编译的引擎生产制品进行 Docker 复测，见 `docker-engine-artifact-only.log`。

| 用例 | 本地证据 | 部署验收缺项 |
| --- | --- | --- |
| RUN-01 | 本机隔离 Docker 栈启动成功。实际六服务、独立 PG/Redis/MinIO 就绪，技能服务确认制品桶可读，模型 Redis 健康。停 app 后就绪 503，恢复后 200 并可受理。 | E2 部署证据仍需采集。 |
| RUN-02 | 初次实测无会话，真实网关经 authority 读取 app 的固定发布。复测缺摘要 400、未知摘要 404、环境不符 409。实际 PostgreSQL 回归覆盖历史修订、跨租户及重复摘要歧义。 | E2 环境的重发对照仍需实测。 |
| RUN-03 | 已用当前模型清单、配额查询、精确技能版本和插件 grant 检查返回资源清单。关联受理中使用的固定发布摘要可从 PG 复核。 | 含模型推理、技能和可下载制品的完整运行对照仍需实测。 |
| RUN-04 | 实际最小栈停止受控模型端点、停用插件、撤销插件授权和停止 app-management。任务及会话前三项均返回带资源对象的 422，第四项均返回 `503 RUN_CONFIG_UNAVAILABLE`。各故障前后 task/session/run 行数一致，恢复后可受理。本机用例结束后 model.call_log 和 engine.tool_call 均为 0。 | E2 的出站计数及其他连接故障证据仍需采集。 |
| RUN-05 | 本机实际 ADMIN、BUILDER、OPERATOR 均 200，有范围的有效门户 USER 为 `403 RESOURCE_MANIFEST_FORBIDDEN`，跨工作区 403。本机 authority 签发的测试集成来源在网关为 `403 SYS-AUTH-403`。 | E2 真实主体及集成凭据仍需实测。 |
| RUN-06 | 同一固定 FLOW 在本机最小和附加健康 Monitor 的后端栈均成功。开始、结束节点顺序一致，PG 回读输出 `{"value":7}` 的规范 JSON SHA-256 一致。 | E2 完整环境及下载产物原始字节对照尚缺。本机运行状态查询收到 403，见 `local-docker-output-readback.json`。 |

启动 Docker Desktop 后，使用本机缓存的 MinIO 和 mc 镜像，按镜像 ID 在 `r60-local-20261207` 运行。工作树编译的 JAR 挂载在临时独立配置内。六个服务共用命名空间内的环回地址，未发布端口，身份目录和模型是受控夹具。实际用到的镜像和 JAR 摘要见 `local-docker-image-ids.json` 和 `local-deployed-candidate-jars.json`。健康、角色、故障和配对证据分别见 `local-docker-health.json`、`local-docker-role-diagnostics.json`、`local-docker-fault-injection.json`、`local-docker-backend-pair.json`。命名空间以外的 E2 或用户服务未参与。本地证据不计为 RUN-01～06 的 E2 通过。

收尾回归的 7 条用例通过并生成网关和引擎制品，见 `final-targeted-package.log`。刷新隔离网关制品后，测试集成票再次查询清单得到 `403 SYS-AUTH-403`，见 `local-docker-integration-source-denial.json`。汇总断言见 `local-docker-verified-summary.json`。应 R-59 协查，实际给本机 BUILDER 授予对样本 FLOW 的访问范围后请求 `POST /admin/debug-runs`，收到 `403 SYS-AUTH-403`，引擎运行数保持 2，见 `local-docker-builder-debug.json`。

证据已采集，隔离 Compose 项目 15 个容器均已停止，见 `local-docker-stopped.txt`。隔离数据库、Compose 配置和夹具保留在本机复跑位置。未停止其他项目。

## E2 隔离候选 A

候选 A 在 E2 主机上使用 Compose 项目 `1109-r57-r60-20261207` 和独立目录 `/home/agent-platform/r57-r60-acceptance-20261207`。私有网络 `Internal=true`，宿主端口映射为空。PostgreSQL、Redis、MinIO 使用该项目独立卷，Authority 使用项目生成的凭据和测试身份目录，模型服务为受控环回夹具。部署过程中仅使用独立项目和已核对的镜像层。主栈容器、配置和数据没有参与。候选源码、JAR 和容器镜像摘要见 [候选清单](e2-candidate-source-and-jars.json) 和 [镜像 ID](e2-candidate-image-ids.json)，隔离检查见 [启动记录](e2-base-start.log)。E2 内核上 Nginx 1.31.3 写 PID 文件失败，候选的边缘代理和静态资源服务改用 E2 已有的 1.27.5 镜像，见 [兼容性复跑](e2-edge-compatible.log)。

| 用例 | 已观测的 E2 结果 |
| --- | --- |
| RUN-01 | 六项后端端点可达，Authority JWKS 返回公开键。引擎 `authority-client-credential` 检查为 OK，实际通过已签名工作负载委托读取应用和依赖。技能启动探针读取到一个已启用插件版本、三个活动 MCP 连接以及可读 MinIO 桶。模型 Redis 7.4.12 为 UP，模型真实读取受控 `/v1/models` 后，依照当前 Redis RPM/TPM 余额返回 `MODEL_READY`。停应用后就绪 503，恢复后就绪和受理 200。[最小栈健康与执行](e2-minimal-trial.json) [故障与恢复](e2-fault-injection.json) |
| RUN-02 | 首次诊断前会话数为 0。缺摘要为 400 `INVALID_INPUT`，未知摘要为 404 `CONFIG_RELEASE_NOT_FOUND`，环境不符为 409 `RELEASE_DIGEST_MISMATCH`。独立样本的旧发布为 SUPERSEDED，新发布为 ACTIVE。两者在显式 `demo` 和省略环境时，均得到各自相同的固定快照，四次均为 200。[首次诊断](e2-role-diagnostics.json) [历史发布复跑](e2-release-history.json) |
| RUN-03 | 同一发布返回九类精确资源。模型、技能、指引、插件、连接、规则、模板、上下文和记忆策略均为 OK。真实运行写入的 manifest、候选摘要、发布摘要和固定绑定可回读。样本执行 START/END 两个节点，尚需通过包含实际技能调用的运行复核执行使用的版本。[装载及固定引用](e2-resource-facts.json) |
| RUN-04 | 模型端点停机、插件版本停用、插件授权撤销分别使任务及会话返回 422，资源条目含对象、ADMISSION 阶段和精确原因。快照服务停机使任务及会话返回 503 `RUN_CONFIG_UNAVAILABLE`。四项各自的任务、会话、运行、模型调用和工具调用行数保持不变。每项独立恢复后两种入口均返回 200。[故障证据](e2-fault-injection.json) [摘要日志](e2-fault-injection.log) |
| RUN-05 | 真实测试身份的 ADMIN、BUILDER、OPERATOR 在授权工作区均为 200，门户 USER 为 403 `RESOURCE_MANIFEST_FORBIDDEN`。有效范围 BUILDER 读取未获授权应用为 403，已签发的集成来源票据为 403 `SYS-AUTH-403`，真实存在的外租户发布为 404 且没有数据体。[角色](e2-role-diagnostics.json) [跨应用](e2-release-history.json) [集成来源](e2-minimum-integration-trial.json) [跨租户](e2-cross-tenant-denial.json) |
| RUN-06 | 固定 FLOW 在最小及加上 Monitor 和前端静态页面的部署均成功。两次使用同一发布摘要和输入，START/END 顺序一致，PG 回读输出均为 `{"value":7}`，规范 JSON 的 SHA-256 为 `9d709bba0358da8fdf5600bb3692fa32d0aa2a19a08152cf4307e0b4240e71ac`。A 对有效集成票的任务提交在模型装载检查收到 403，尚未取得外部结果原始下载字节。[门户配对](e2-portal-pair.json) [外部任务受理](e2-minimum-integration-trial.json) |

候选 A 的 Authority 审计确认，外部 FLOW 已通过应用发布和快照读取。引擎转发 `model.deploy-resources.check` 获批，模型服务接收授权时却以 `INTEGRATION_PATH_FORBIDDEN` 拒绝。修订让四条精确的受理只读操作在签发端与接收端沿用 `INTEGRATION` 来源，其余运行跳仍要求 `DELEGATED`。[候选 A 授权审计](e2-integration-authority-safe-audit.log)

## E2 隔离候选 B

替换同一隔离项目中的后端候选镜像，保留独立卷和受控服务。全部管理端点为 UP，三个授权门户角色继续为 200，USER 继续为 403。[候选 B 摘要](../2026-12-07-R57-R60/e2-candidate-b-artifacts.json) [健康与角色复测](e2-b-health-role-regression.json)

候选 B 使用真实集成凭据出票，查询资源清单仍被网关以 `403 SYS-AUTH-403` 拒绝。相同票据通过固定发布的外部任务受理，实际任务达 `SUCCEEDED`，结果和附件均为 200。下载的 11 个字节为 `{"value":7}`，SHA-256 与结果回执一致，且 `publishedDigest` 等于该应用发布候选摘要。[外部受理与下载回执](e2-b-complete-integration-trial.json) [原始下载字节](e2-b-complete-actual-download.json)

| 对照 | 核验结果 |
| --- | --- |
| START/END FLOW | 最小和完整部署各提交一个不同请求，得到两个不同运行 ID。两次均为 SUCCEEDED，使用同一发布和模型装载配置，节点顺序一致，原始下载逐字节相同。[两份完整回执](e2-b-basic-pair.json) |
| START/SKILL/END FLOW | 同一发布 `6ea85fed4f3562c0d1216e1a88be8e235e235901377632d835bf18e8e7e50974` 在两个部署中各执行一次，真实 HTTP 技能均为 `r57-controlled-read-bound@1`，精确契约 SHA-256 为 `4736c7b015b8cf0da6f6f41c27d49f079b8ccc54c59b8c0f04906b22c78ee466`。两次依序完成 START、SKILL、END，任务回执和实际下载均为 200。原始输出 `{"ok":true}` 的 SHA-256 为 `4062edaf750fb8074e7e83e0c9028c94e32468a8b6f1614774328ef045150f93`，分别与持久事实和下载回执相符。[对照与断言](e2-b-protected-pair.json) [最小栈下载](e2-b-pair-protected-minimum-actual-download.json) [完整栈下载](e2-b-pair-protected-complete-actual-download.json) |

两次受保护技能对照都已固定并验证 `demo-provider` 第 1 修订和 `demo-model` 条目 1，模型清单实际检查为可装载。该只读 FLOW 没有推理节点，两次模型推理调用均为 0。RUN-03 和 RUN-06 已取得资源装载、固定技能真实调用、输出契约和下载对照的证据，含实际模型推理的同一发布对照尚缺。最小栈探针仅短暂停止本项目的 Monitor 与前端，结束后两项均恢复 200。[最小部署与恢复记录](e2-b-pair-protected-minimum.log)

## E2 隔离候选 C

PLN-06 使用独立的 `r60-pln06-flow` 测试发布。集成来源提交 PLAN 和 FLOW 各返回 `403 SERVICE_AGENT_ONLY`。另一个应用的有效凭据用同一主体查询结果和下载附件，分别返回 `403 APP_BINDING_DENIED`。切换当前发布后，原请求重放返回原任务和原发布，同请求号异参为 `409 REQUEST_REPLAY`，新请求运行新发布。两份成功结果均由实际 `task_step.entry` 关联 FLOW，下载字节和各自回执摘要一致。无有效冻结图返回 `409 FLOW_SNAPSHOT_INVALID`。验收后恢复旧指针并撤销两份临时凭据。[切换、重放和归属证据](e2-c-pln06-replay-and-ownership.json)

普通 AGENT 在单独的 CHAT 发布 `fc54892b1f0777c0d03a29983e8a6b64d919fd32481e6da683c5b36d8beb6ab4` 实际运行。最小和完整部署均通过同一个固定模型绑定，各产生一次计量请求和一次模型推理请求，模型服务计费事实均为 SUCCEEDED。两边实际发送的请求摘要、节点、业务文本、模型和用量完全相同。下载分别为 647 字节并匹配相应回执，原始字节中的运行、事实、调用和主体标识各自不同。测试采用专用的受控模型端点和 `LOCAL` 信任标签，早先不匹配的测试标签被拒且未出站。CHAT 证据和上表的 SKILL FLOW 发布相互独立，RUN-03 和 RUN-06 尚无同一发布同时实际推理与技能出站的对照。[两种部署的模型调用](e2-c-ordinary-agent-pair.json) [下载字节比对](e2-c-ordinary-agent-download-comparison.json)

## 最小运行时复跑

在独立 Linux 主机准备 `deploy/compose-test.yaml` 已登记的本机 IAM 覆盖文件、单独的 PostgreSQL/Redis/MinIO 凭据与固定镜像。为覆盖文件配置 `R60_MINIO_IMAGE`、`R60_MINIO_CLIENT_IMAGE`、`R60_EDGE_IMAGE`，以及与固定发布作用域一致的 `R60_ENVIRONMENT`，默认作用域为 `demo`。准备发布引用的可达模型、用于故障注入的插件、连接和授权记录。

```sh
docker compose --env-file /path/to/isolated.env \
  -f deploy/compose-test.yaml -f deploy/compose-lightweight.yaml config -q
docker compose --env-file /path/to/isolated.env \
  -f deploy/compose-test.yaml -f deploy/compose-lightweight.yaml up -d
```

最小栈运行入口为 `127.0.0.1:18190`，代理只转发 `/v1/`。引擎的本机健康检查走 `18182/actuator/health`，同时探查技能目录、模型网关和应用的本机管理端。成功初始化 MinIO 桶后启动引擎和技能服务。完整对照使用另一台隔离主机或同一主机的独立空闲时段，避免 `network_mode: host` 的端口冲突。
