# V-07 用户管理联调复核（2026-12-11）

本轮补测了真实管理台导入、UM 只读访问、普通用户拒绝及既有审批双端回读。沿用本机 local-v12 和已发布的 um-assistant v3。没有新建审批单、代为确认、重新发布或切换 IAM。

| 编号 | 操作 | 期望与实测 | 证据 |
| --- | --- | --- | --- |
| D-00 | 复查凭据、用绑定身份调列表 | 56–58 号摘要均 64 字符，签发审计 285–287 响应长度为 0。用户列表业务码 200，总数 17。三个助手查询仅返回编号、状态和总数。审批身份查密钥目录得到业务 403 | [脱敏接口摘要](queries.json)、[两库回读](readback.json)。登录沿用[前轮](../embed/README.md) |
| D-01 | 将 UM 文档投影导入快速构建向导，打开五张契约卡 | 三项 GET 只读，两项 PUT 有副作用并预填 ADMIN 确认，五项均识别 X-API-Key | [操作选择](operations.png)、[批准卡](contracts.png)、[预览响应与卡片断言](preview.json) |
| D-02 至 D-05 | 核查认证方式、审批约束和出票 | 导入器按文档确定认证头，强制管理员选择已登记引用。新网关一次性票据复测见 [C-02](../../V-C02/README.md)，取代旧版可复用结论 | [原手工契约、双门和发布记录](../README.md)。本轮向导停在契约卡，未创建重复草稿 |
| D-06 至 D-08、D-10 | 对照引擎、UM 审批和操作日志 | 调用 172、179 查询成功。173、175 经不同于发起人的审批人确认，业务码均为 200。127 已批准，128 已驳回，UM 日志 309、310 对应。另一次 129 仍待确认，调用 180 状态 REGISTERED，UM 仍待审，不能计为写成功 | [本轮回读](readback.json)、[原界面及回执](../embed/README.md)。只读查询仍无逐项 UM 操作日志 |
| D-09 | USER 在真实对话会话发起批准请求 | HTTP 403，SYS-APP-4031。修复前有孤立轮次，修复后轮次、事件、运行均为 0，nextTurn 保持 1，临时主体已停用 | [旧会话回读](before.json)、[复测响应与落库](denied.json)、[脚本](deny.py) |
| D-11、D-12 | 复查同名映射与测试账号 | u18-link 对应 local-v12 USER，UM 账号和本地映射均已停用。登录沿用前轮人工映射结果。可选 IAM 切换未做 | [回读](readback.json) |

## 两项修复

- D-09（B）原引擎先写轮次、消息和事件，再在准备运行快照时拒绝请求，导致下轮可能被无运行号的记录阻塞。现在新轮次预留前复用冻结应用的角色与属性校验，保留运行阶段复查及既有请求幂等恢复。历史记录未回填。隔离 PostgreSQL 复现后验证了同一会话主体失去角色或区域权限两种情况。
- D-01（B）原导入器只能识别 Bearer。现在仅增加运行时已有的固定 X-API-Key 请求头，拒绝其他头名、查询传密和组合认证。草稿从服务端重新解析的文档取认证方式，客户端不能覆盖。未声明认证时保持既有兼容行为。

## 复跑与边界

UM 的原始 /v3/api-docs 为 OpenAPI 3.1.0，直接导入仍返回 OPENAPI_VERSION。运行 [export_um.py](export_um.py) 可从本机 UM 导出[五操作 3.0.3 文档](um-openapi.json)。这是针对本次 UM 的受限投影，沿用实际目录返回结构，限定审批正文只含意见，增加业务意图查询参数，限定 JSON 和成功业务码。未包含出票等管理操作。UM 升级后需重新核对字段。

从 AP 根目录运行以下命令。向导脚本仅走到预填检查。实际新建技能还需按[既有手工契约](../../../../scripts/v07_orders.py)配置 UM_ADMIN、region、对应租户凭据引用和单步审批的 businessIntentInput=intent，逐项完成发布门禁。不得直接发布默认角色或默认属性映射。

~~~powershell
python -X utf8 docs/evidence/V-07/recheck/export_um.py
node docs/evidence/V-07/recheck/wizard.mjs
$env:V07_LOCAL_TEST='agent_platform_u01_e2e'
python -X utf8 docs/evidence/V-07/recheck/deny.py
~~~

最后一项只用于指定的本机联调库，会创建随机 USER 映射并在退出时停用，保留审计和空会话。不要重放既有业务写操作。

[回归摘录](regression.txt)包含先失败后通过的记录。JDK 21 下为引擎设置 ENGINE_PG_TEST=true、ENGINE_PG_URL 指向新建一次性测试库、AGENT_DB_USER 和 AGENT_DB_PASSWORD。测试会清理专用表，禁止指向联调库。此次专用库已在测试后移除。

~~~powershell
mvn -pl engine-runtime -am test "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=ChatTurnEventLinkageTest,ChatSessionsTest,EvaluationConversationSessionTest,ChatSessionConfigPinTest,ReplayRoleModeTest"
mvn -pl skill-registry -am test "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=OpenApiImportsTest,OpenApiImportControllerTest,OpenApiHttpMappingTest,AuthSchemeTest"
cd web
npx vitest run tests/openapi-import.test.ts tests/quick-build.test.ts tests/quick-build-wizard.test.ts
npx vue-tsc --noEmit
~~~

引擎 16 项、导入和鉴权 32 项、前端 24 项全部通过，类型检查通过。UM 本机现有 JAR 解包后使用 BOOT-INF/classes 和 BOOT-INF/lib/* 作为类路径，编译运行 scripts 下 AssistantSecurityCheck、AssistantTicketCheck 均退出 0。后者使用本地模拟出票服务。

本机 18083 已备份后重启。现有联调库已应用仓库缺失的 V323、V324，临时打包从原服务包逐字节保留这两份迁移。新旧包 BOOT-INF/classes 下 198 个文件仅 OpenApiImports.class 不同。未写回历史迁移。备份位于受忽略的 .local/v07-backup-1211，打包和服务日志为 .local/v07-package-1211.log、.local/v07-skill-service.log。新包 SHA-256 为 46be999a9a0530ee50cc5d8ed996e7e59a8c3d31271853048b283aa38d1ba2c5。

历史 UM 日志含 apiKey 字样的记录仍有 49 条，只做聚合计数，未导出内容或轮换密钥。管理员需核查受影响范围并轮换。56–58 号测试凭据于北京时间 2026-12-11 23:11 左右到期，后续联调需核查有效期。正式 IAM 签发、独立业务语义回执和外部模型仍未验收。
