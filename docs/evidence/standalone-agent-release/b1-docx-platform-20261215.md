# DOCX 平台本机接线与验收记录

2026-12-15 在 `feature/offline-agent-release-upgrade` 的同一工作树验证。候选含连接配置入口 `9c8a0272`、独立 DOCX 服务 `76a72565` 及本次 Java 接线。使用 WSL 独立网络命名空间，仅起 loopback，无 IPv4 或 IPv6 默认路由。正式 Authority、Gateway、Skill、App、Engine、PostgreSQL 16、Redis、MinIO 均运行于本机，DOCX 服务运行于锁定的 Python 3.12 OCI 根目录。E2 未参与。

## 已实测

| 路径 | 实测结果 |
| --- | --- |
| 平台分模块编译和打包 | `mvn -o -B -ntp -pl authority-service,skill-registry,engine-runtime,platform-gateway,app-management -am -DskipTests package` 成功。 |
| 票据与技能适配定向测试 | 公共调用绑定 2 通过，正式 Authority 5 通过，Skill 76 通过。累计 83 通过、0 失败、0 跳过。覆盖角色绑定、原 `app-version`、换资源拒绝、查询票不能签发写票、双操作连接筛选及 DOCX/ZIP 扩展名。 |
| 正式门户产物落库和读回 | 上传、原主体下载均 200。DOCX 文件 35,617 字节，精确 MIME 和 `.docx`，SHA-256 `d44d6d41abdc2f2eeae2a5ee5dc98d2fa16b8021dc299184e3e5484eac7c7e71`。同租户其他主体下载返回 404 `ARTIFACT_NOT_FOUND`。 |
| 正式 Authority 与文档服务联通 | 使用实际发布试点 `docx_pilot_1517d2@1` 及 `0a6479d7ab27cd928204f6829a3becd1937a35825b30decfd773acd695f4e518` 作签名资源，测试夹具通过正式服务交换签发 DOCX 票。读取金样 5 段完全一致，损坏输入 400 `DOCUMENT_INVALID`。 |
| 两种写入模式与只读回执 | 无模板和有模板各生成一份 DOCX。重复同一调用均返回原回执，独立只读票查询均 200，签名取件均 200，另一主体取件均 404。两份文件分别为 36,597、36,795 字节，核对内容、MIME、扩展名、长度和 SHA-256。 |
| 正常建连接与草稿 | 正式门户已创建并批准 `doc-toolkit@1` 连接档案、环境绑定和精确读写操作授权。另两主体写连接配置均 403。正常创建读、写 DRAFT，分别为 `skillVersionId=15`、`16`。 |

两种写入以精确冻结技能的协议夹具取证。文档服务实际验了 Authority 发出的签名票和业务字节。平台上传下载和文档协议分别取证，尚待用同一次 Engine 真实调用串接两段。

## 正常预检、发布和真实读取

| 路径 | 实测结果 |
| --- | --- |
| 草稿专用票与发布门 | 正常门户在本机无默认路由的命名空间完成一次读取及有模板、无模板两次写试渲染。三个同摘要预检均 200，两次越权预检均 403，新增文档调用、SQLite 写回执和 Engine 工具调用均为 0。Python HTTP 定向 9 项及套件 31 项通过。写预检票访问生产写入路由被拒绝。 |
| 冻结文档连接 | 两个 v1 已通过正常发布，定义未含冻结连接。通过正常草稿升级冻结 `doc-toolkit@1` 档案、`doc-toolkit@1` 环境绑定及 `test` 环境，读写各固定其操作。v2 未生成同版本预检证据前各返回 409。生成精确预检及选型报告后均发布，v1 保持原摘要并由正常发版归档。 |
| 正常门户模型选型 | 正常 `acceptance` 由真实授权的 `deepseek-flash` 完成，读写各 1/1。只发送标记为 `public` 的合成工具参数和选型问题。文档样本、写入内容和文件字节留在本机。 |
| 连接与票据回归 | 打入已有 Goal Schema 的候选六模块同 reactor 打包。公共测试 2、Authority 7、Skill 78，共 87 项通过、0 失败、0 跳过。 |
| 正式 App 评测与发布 | `docx_read_pilot_05f161@1` 冻结唯一 `doc_docx_read@2`，候选 `8f8cfab8efcfbd6c90875871466cc52993e16052c5afe77d27d292d040bbdbd3`，评测 `er_bcf3dd12-43bb-4f77-80a8-d4fb374ee08e` 状态 `ACCEPTED`。 |
| 单次实际读取与主体隔离 | 经 Gateway 用已确认的精确计划启动 `task-6b0f330921f94adc9edb`，终态 `SUCCEEDED`。`callId=1`、`factId=sf:1:5`、`callKind=FORMAL`、`isMock=false`，同一签名读调用返回 200，五个结构化块逐项匹配 `docx-golden.json`。另一主体请求同任务结果返回 403 `TASK_OWNER_DENIED`。 |

| 普通发布版本 | 技能版本 ID | 冻结候选 SHA-256 |
| --- | ---: | --- |
| `doc_docx_read@2` | 17 | `cd722c16160c3345c7b4423321a9716d390a01c7d3affb2c81119a668370b24e` |
| `doc_docx_write@2` | 18 | `de167a309b5bf457611eba4d5d9a848661162de1f3553b2bd6ce27132ee1ba6d` |

读取事实摘要为 `88d3a15bcb404bc09b69565d5a81fafcad863fadc3d004b746e1a1a8003e5464`。试点计划继承 App 已冻结的唯一技能范围，计划步骤仍以 `skill:code@version#digest` 表达。首轮精简测试快照漏带 `contracts/semantic-runtime-goal-v1.schema.json`，Engine 评测及 App 预检失败，按仓库原 POM 资源声明补入两模块后通过。重试为每个测试任务生成唯一 planId，符合本机 PostgreSQL 的租户内计划唯一约束。

## 单独验收的正式写入

读写技能的普通发布与读取已取证。正式计划独立写确认、按原调用领取、归档后下载，继续以同一候选的写入整链回执验收。预检成功与签名文档协议回执分别证明对应接口阶段。

可复查日志位于当前 worktree 的 `.local/b1/platform-docx/`。`windows-preview-v2-verify.log` 记录候选打包和定向测试，`recovered-preview-isolation.log` 记录预检越权、回执和工具调用计数，`formal-docx-v2-read-retry.log` 与 `formal-docx-v2-write.log` 记录正式技能发布，`formal-docx-v2-app-retry.log` 和 `formal-docx-v2-read-golden.log` 记录正式 App 和读取。历史 `targeted-final.log` 有一项把服务票有效期误与短期决策有效期比较的断言失败。历史 `targeted-approved-connection.log` 在缺少测试环境租户凭据映射时有 6 项失败，补齐测试夹具后复跑通过。`probe-docx-wire.log` 包含 HTTP 协议回执。连接配置和早期试点 App 发布回执位于 `.local/b1/drafts-api-connected.log` 与 `.local/b1/docx-pilot-evaluate.log`。
