# R-58 MCP 双传输本地验收证据

依据 1109 接口稿 §9.4、数据库稿 §8、测试细则 §12 MCP-01～06。基线为 `c4eab377`。本地线使用受控回环 HTTP 服务和独立 PostgreSQL `agent_platform_r58_test`。

## 基线与首个失败测试

使用 Java 21 和工作树离线 Maven 缓存。命令在仓库根目录运行。

```powershell
$env:JAVA_HOME = 'C:/Program Files/Eclipse Adoptium/jdk-21.0.12.8-hotspot'
mvn -o -B '-Dmaven.repo.local=.tools/m2' -pl skill-registry -am '-Dtest=McpAdapterTest,McpManagementTest,McpResourceLifecycleTest,McpSchemaBoundaryTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
mvn -o -B '-Dmaven.repo.local=.tools/m2' -pl skill-registry -am '-Dtest=McpStreamableHttpTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

| 检查 | 结果 |
| --- | --- |
| 既有 MCP 基线 | 69 项，62 通过，7 项因数据库相关环境条件跳过。 |
| Streamable HTTP 新用例 | 基线 8 项全部显示未实现，4 项断言失败，4 项报错。旧适配器发出 GET 并收到测试服务的 405。测试服务记录零个 POST initialize、零个 tools/call。 |
| 独立 PG | 在回环端口 25459 建立并查询 `agent_platform_r58_test` 成功。数据库用例待实施。 |

## 本地复测

2026-12-07 14:39 的聚焦回归在独立 PG 与两个受控 MCP 服务上运行。92 项，85 通过，7 跳过，零失败、零报错。跳过的是 `McpManagementTest`，它依赖原独立环境的数据库配置。前端资产页用例 13/13 通过，Vue 类型检查通过。

```powershell
$env:AGENT_R58_TEST_JDBC = 'jdbc:postgresql://127.0.0.1:25459/agent_platform_r58_test'
mvn -o -B '-Dmaven.repo.local=.tools/m2' -pl skill-registry -am '-Dtest=McpRegisteredR58Test,McpMigrationR58Test,McpConnectionTest,McpStreamableHttpTest,McpAdapterTest,McpManagementTest,McpResourceLifecycleTest,McpSchemaBoundaryTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

在 `web` 目录运行 `npm test -- tests/asset-pages.test.ts` 和 `npm exec -- vue-tsc --noEmit`。

| 检查 | 本地证据 | 现场剩余 |
| --- | --- | --- |
| MCP-01 建档与握手 | `McpStreamableHttpTest` 记录 POST 首报 2025-06-18，验证协商两个版本，拒绝 2024-11-05 的 Streamable HTTP，协议错误不回切。`McpRegisteredR58Test` 验证独立旧版 SSE 服务 2024-11-05、直配和 `mcp-local@3` 批准档案路径。 | 通过网关及真实 App 档案服务在 E2 复验。 |
| MCP-02 目录 | 真实 Streamable HTTP 两页目录混用 JSON 和 POST SSE，保存输入和声明的输出 Schema，合法空目录通过。旧 SSE 也完成真实目录读取。`McpConnectionTest` 验证完整批次及新增／变更／移除。 | E2 实际服务目录证据。 |
| MCP-03 真实调用 | 两种远端协议及批准档案三条路径各完成真实工具发现、审核、受控调试、连接证明、选型验收、发布和正式调用。MCP 工具服务记录名称、参数和次数。实际 PG 调用事实包含六个冻结字段、`callId` 和原 `skill_version_id`。引擎领用和模型选型为受控夹具。 | 独立 E2 现场链路和真实角色授权。 |
| MCP-04 失败分类 | 回环服务 401/403、连接时限、拒绝连接、协议错误各有测试。分段发现失败保留原目录，POST SSE 拒绝提供匹配响应时业务调用进入 `RESULT_UNKNOWN` 且只发一次。 | E2 凭据错误、网络例外和原目录保留证据。 |
| MCP-05 批次与修订 | `runningReplayAndLateBatchesPreserveLatestCompleteDirectory` 验证同请求读 `RUNNING`、乱序、配置修改和停用。迟到批次记失败且仍可回读原回执，完整目录指针保持在较新的成功批次。旧探针投影测试验证改配置后写回被拦截。 | E2 当场复跑。 |
| MCP-06 版本及兼容 | CHANGED 审核为同技能 `@2`，原发布仍持有旧绑定。漂移记录 `MCP_TOOL_SCHEMA_CHANGED` 且 `tools/call` 次数不变，停用和批准档案撤权在首个 MCP 请求前拒绝。已校验的控制台授权夹具验证工作区明确授予工具时可读、仅授予连接时工具列表为空、更换已授权 `appCode` 或撤权后拒绝，投影不含端点及凭据。旧无档案 SSE 用例继续通过。V322 历史输入摘要和既有 V901 的乱序迁移成功，重复迁移零新增。 | 现场用户经网关的工作区读权限和 E2 回归。 |

协议依据为 [MCP 2025-06-18 Streamable HTTP](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports) 和 [MCP 2025-03-26 Streamable HTTP](https://modelcontextprotocol.io/specification/2025-03-26/basic/transports)。

## E2 隔离回归

测试服务、网关探针、数据库事实查询都保存在本证据目录。测试服务仅绑定候选私有网络的 `127.0.0.1:19470`。上传至隔离目录的 `fixtures/r58` 后，用候选 Compose 主清单及测试覆盖文件启动独立服务。当前 Python 镜像为候选本地别名，覆盖文件禁止拉取镜像和发布宿主端口。

```bash
cd /home/agent-platform/r57-r60-acceptance-20261207
docker compose -p 1109-r57-r60-20261207 -f compose.json -f fixtures/r58/e2_mcp_overlay.json up -d --no-deps --wait r58-mcp-peer
docker compose -p 1109-r57-r60-20261207 -f compose.json -f fixtures/r58/e2_mcp_overlay.json exec -T r58-mcp-peer python -B /opt/r58/e2_mcp_probe.py --debug
```

探针仅向候选回环的签票端申请 20 分钟测试票，并用 ADMIN、BUILDER、USER 分别走网关。输出保留请求 traceId、签票 jti、目录批次、Schema 摘要和远端发包事实。每次运行生成 `r58-` 前缀，通过 [事实查询](e2_mcp_facts.sql) 核对候选 PostgreSQL 的同前缀记录。需要已登记的应用才能加跑 `--builder-app`，需要可调用且支持工具选型的模型条目才能加跑 `--model-entry`。

本地使用工作树 Java `McpAdapter` 对同一 E2 测试服务验证三个协议版本。各协议读取两页目录，并且在核对冻结 Schema 摘要后向 `echo` 各发起一次 `{value:7}`。服务端共记录 33 个事件。[适配器原始输出](e2-peer-local-adapter-smoke.txt)

### 隔离候选第一轮 `r58-5e23623b`

运行环境使用六个应用服务和真实 authority。MCP 测试进程的端口发布为 `{}`，与候选共用私有网络。三种测试主体从该候选的 authority 获得签名票。网关和远端共形成 80 行 JSON 事件，PostgreSQL 独立回读 19 条记录。[网关与远端原始记录](e2-gateway-run-1.jsonl) [PostgreSQL 事实](e2-postgres-run-1.txt)

| 条目 | 现场结果 |
| --- | --- |
| MCP-01 | 直配三种握手成功。Streamable 发起 2025-06-18，协商 2025-03-26 时后续请求和关闭携带协商版本。两项批准档案在创建处返回 403，待第二候选复跑。 |
| MCP-02 | SSE 和 Streamable 两种直配返回实测两页。验证输入 Schema、声明的输出 Schema 及新增、变更、移除。无完整目录和过时批次的审核返回 409。 |
| MCP-03 | USER 建档被网关拒绝且远端零请求。两条真实受控调试在 IAM 返回 `SYS-AUTH-403`。本轮没有 DEBUG 成功事实、模型验收、发布及正式调用事实。 |
| MCP-04 | 认证 401、协议不支持、第二页错误、超时和拒绝连接均按预期分类。原可用目录保留。测试服务无传输回切。业务结果未知的实际对账本轮尚未进入。 |
| MCP-05 | 同请求读取 RUNNING，后发批次发布后早发批次按过时记终态。修改修订和停用后迟到发现均记失败，新修订目录及测试投影无写回。另有真实连接测试在途修改，探针握手回复被明确标记为 `REVISION_CHANGED` 并丢弃。[在途连接测试](e2-late-probe-run-1.jsonl) |
| MCP-06 | Streamable Schema 变更重审生成同技能 `@2`，第一版冻结绑定仍可回读。连接精确修订通过独立目录发现并授予工作区，BUILDER 得到 200 的脱敏详情和空工具列表。其他已授权应用、伪造应用和原应用撤权后均 403。检查过程零远端 I/O。旧发布、正式调用时漂移拒绝以及明确工具授权正例待 E2。[工作区记录](e2-workspace-run-1.jsonl) |

候选第一轮的两个中断点均为 IAM 403。网关构建路由遗漏了已登记的连接档案和环境绑定写入，且档案解析的 skill→app 转发被接收端当作 gateway 构建请求。候选修订已添加精确的管理员写路径，使用真实的全租户 ADMIN 授权与 `integration.manage` 审计。仅 MCP 测试、发现和审核可沿已验证主体转发到 `app.connection.resolve`。本地路由、角色及 authority 聚焦回归 18 项通过，真实 authority 双跳回归 5 项通过，包括精确源动作允许和另一构建动作被拒。[本地验证日志](profile-gate-green.txt) [authority 双跳](profile-gate-authority.txt)

候选 B 已路由到 App，连接档案创建仍在接收端拒绝，返回 `SYS-APP-4031`，远端零请求。候选 C 的 App 控制器按入站网关、门户来源、同主体、精确动作及匹配资源复查当前全局 ADMIN 授权。接收端回归验证授权角色从 App 数据库投影，错路由和仅在票面自报 ADMIN 的 BUILDER 被拒。28 项本地测试全部通过。[候选 B](e2-gateway-run-b.jsonl) [候选 C 接收端本地测试](profile-gate-c-receiver.txt)

调试的首条拒绝发生在 skill→engine 的 `skill.draft-test.start`。该通道当前沿用 `platform-build` 资源，engine 的接收条件要求其调用者为 gateway。单放行该入口后，`createDraftTest` 仍调用只支持旧认证的 `RuntimeClients.get`，随后创建缺少 IAM 运行承接授权的异步 DEBUG。耐久调试需要把门户技能版本选择、引擎登记和非 Mock 调用事实绑定到同一个经验证的操作，再由带 attempt 与参数摘要的 worker 执行。现有旧式调试路径的拒绝保留。

### 隔离候选 C `r58-7c0143c7`

两套版本化档案、两个环境绑定均从网关创建并批准。SSE 2024-11-05 和 Streamable HTTP 2025-06-18 各从实际服务读取两页，按完整目录和精确摘要审核为技能草稿 `@1`。两次全局 BUILDER 授权请求均被拒。ADMIN 各授予精确 `skill.<code>` 用途 `read`，App 和 Skill PostgreSQL 事实回读共 12 行。独立无档案草稿也通过网关沿原 SSE 路径发现两页。[候选镜像摘要](../2026-12-07-R57-R60/e2-candidate-c-artifacts.json) [两套档案复验](e2-gateway-run-c.jsonl) [PostgreSQL 回读](e2-postgres-run-c.txt) [旧 SSE 草稿](e2-legacy-run-c.jsonl)

MCP-01、MCP-02、MCP-05 的 E2 核验已齐。MCP-03 的实际授权和治理事实已采集，技能发布后的两种传输正式调用仍缺。MCP-04 的连接与发现失败矩阵已采集，业务结果未知的正式调用对账仍缺。MCP-06 的重审、工作区连接只读授权、撤权及无档案 SSE 发现已采集，旧发布固定版本、正式执行的漂移零调用与工具级授权正例仍缺。现有受保护 FLOW 仅放行精确只读 HTTP，受保护 CHAT 初轮也没有 MCP 工具的正式分发承接。

16:10 的最终 MCP 聚焦回归共 92 项，85 通过、7 项因旧管理测试环境条件跳过、零失败。本地受控夹具覆盖了现场未走通的正式技能调用形状、快照漂移断路和未知结果不重发。[最终聚焦回归](local-final-mcp.txt)
