# 台账 30 联合验收回执

2026-12-15，本机最终业务代码为 `f025f4faea0d8e3554a3ec24cb34b9be6cd39eed`。从该提交导出干净 Git 源码打包，归档 SHA-256 为 `2ec138af71dd550e2dc251a4e98b21ce8606fd1a2e193e0801cf7c268e509209`。对照基线为 M5 本机签收提交 `144b77cb211cc7dd6eff8bbc7401ba68030edd9a`，其 U 批对照从 `6f787bbc` 继承。

| 核对项 | 回执 |
| --- | --- |
| 最终 Java reactor | 父 POM 与 11 个 Java 模块离线打包通过。14 个定向测试类共 61 项通过，失败、异常、跳过均为 0。admin-common 3、Bundle 2、App 29、Engine 18、Authority 8、独立运行时 1。Engine 含专用 PostgreSQL 16.15 的四项能力冻结回归。 |
| 前端对照 | 三端生产构建通过。当前提交与 `6165d528` 的 `web/` 目录无差异，该源码完整复跑 819 项，816 通过、3 失败、0 跳过。用两个并发测试进程复跑，首次高并发时的五次超时均不再出现。 |
| 已知基线失败 | `chat-session-restore.test.ts` 两条会话恢复断言与 `semantic-product-mounts.test.ts` 的外部本体视图夹具缺失，在独立 M5 归档复现同名失败。原 A10 的平台 API、技能和模型 SSE 已知失败保留原回执。 [平台基线失败明细](m5-platform-a10-regression-20261215.md) |
| 路由及内置引用 | 最终提交扫描 383 个处理器及 396 项服务目录，缺失 0，发现 17 项历史目录项未对应现行处理器。真实语义配置挂载回归验证普通保存更新正确修订，保留原提示词、技能和目标，剔除两种服务器维护的内置字段。 |
| 六项能力与受权派发 | 合成文件走正式 IAM，四读两写验证输出和权限。固定能力包 `platform-docs@1.1.0` 发布与技能摘要完整冻结。正式 PLAN 读取命中五段金样，下游一次，另一主体读取结果 403。撤掉插件授权后同输入零新增出站，旧发布事实可查。 [格式验收](b1-document-formats-20261215.md) · [精确计划](b2-ex10-assembly-20261215.md) · [插件权限](b2-plugin-resolution-local-20261215.md) |
| 正式 CHAT 与历史 | `builtin_docx_chat_pilot@1` 完成正式 ACCEPTED 评测及授权导出。真实 DeepSeek 首轮工具定义为空，App 执行快照保留两项 PLAN 引用。正式试点签包、普通升版与旧版运行、App 级和平台级的停用均有独立回执。 [正式发布](b3-builtin-chat-formal-20261215.md) · [正式归档](b3-builtin-docx-formal-delivery-20261215.md) · [普通升版](b3-builtin-version-upgrade-20261215.md) · [正式停用](b3-builtin-flow-formal-20261215.md) |
| 终版平台实际请求 | 本机隔离平台滚动加载本提交的 App 与 Engine JAR。正式 `platform_docs_case_plan@1` 再次通过真实计划确认，DOCX 服务实际读 1 次，其他文档请求 0，另一主体查结果 403。五个发布快照及两项历史任务前后摘要一致，历史回读零出站。B2 已撤回的插件授权保持拒绝。 [终版平台进程与请求回执](joint-final-18480-f025f4fa-20261215.md) |
| 同包实际外部模型 | `builtin_docx_chat_pilot@1` 在本机独立 lite 重新验签安装，登记并连测获准的 DeepSeek HTTPS。合成运行 `r_6b4a2e130c554aacaa1a26f0486c2be5` 成功，模型输出 `DOCX_READY`，工具为空，确认沿用已保存答案，文档业务出站为零。只读 SQLite 复核为一个提案和一条助手消息，计划摘要 `sha256:e242931279cd579016050fc26567daa9803f43aed366ff0896c67e5d13b38dfb`，模型配置摘要 `sha256:64f1460b0c72120a0ff239e9b17e76afdb12e162b4785dbfa93848903f29acb8`。本机脱敏回执为 `.local/b1/platform-docx/published-docx-lite-external-receipt.json`。 |
| 锁定文档服务定向回归 | 最终源码在本机 Windows 与以 UID 65532 运行的隔离 Linux Python 3.12 各复跑 40 项，分别为 40 通过、0 失败、0 异常、0 跳过。包括六种格式、正式文档票据、文件限额、跨主体、模板归档和回执权限。 |
| 独立发布及退回 | 随包 Java 读取原正式签名，完成 DOCX 文件读写、双确认、未知结果查证和跨主体拒绝。原正式 `um-assistant@3` 使用同套 CLI 和其原信任链复跑。另用同应用签名测试版演练排空超时、失败自检、按当前信任退回。两份正式包分别使用各自原信任域。 [正式介质与回退](joint-lite-offline-media-formal-20261215.md) |
| 固定模板与部署材料 | 已发布 `approved-code-text@1` 受权渲染和固定模板产物实际下载，同一金样在 Windows 与 Linux 摘要一致。Compose 配置校验成功，DOCX 服务用锁定 Linux Python 根和非 root 进程实跑，适用环境按文档服务及独立版使用说明准备。 [固定模板](b4-fixed-template-portal-20261215.md) · [独立版安装](../../../deploy/standalone/OFFLINE-DELIVERY.md) · [文档服务部署](../../../deploy/doc-toolkit/README.md) |

Java 的测试选择、实际模块结果和本机原日志索引在 `.local/b1/joint-f025f4fa-reactor-results.json`。文档测试记录为 `.local/b1/media30/final-f025f4fa-doc-toolkit-tests.log` 和 `.local/b1/media30/final-f025f4fa-doc-toolkit-windows-tests.log`。命令如下。

```powershell
mvn -o -B -ntp -fae '-Dtest=DocumentToolkitInvocationTest,PortableDocumentToolTest,AppBuiltinSkillsTest,FrozenBundleSourceTest,PublicationPluginPinsTest,PlatformDocsDeclarationTest,PlannedExecutionToolPolicyTest,RuntimeReleaseSkillsTest,InitialChatRulesBuiltinTest,DelegatedForwardContractTest,LocalDocumentAssetsTest,GraphValidatorTest,GraphRulesTest,CapabilityRunSnapshotTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-DargLine=-Xmx768m' package
npm --prefix web run test -- --run --maxWorkers=2
npm --prefix web run build
node scripts/verify-routes.mjs --json
python -m unittest discover -s deploy/doc-toolkit/tests -v
```

PG 测试连接使用本机新建专库，测试配置独立注入。平台和运行时使用本机隔离候选，正式模型使用已获授权的外部连接与合成输入，流程比较及响应丢失使用确定性夹具。资源目标 A12 保留 M5 实测和待评审口径。 [资源实测](m5-offline-media-resources-20261215.md)
