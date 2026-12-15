# 能力包来源发现的本机正式 IAM 回执

六项文档技能通过正常发布后，在同一正式 IAM 候选实测 `platform-docs@1.0.0`、`@1.1.0`。两个包绑定版本行 1、3，声明摘要为 `80efb503ca1db24f6669f63975c515c583470e5ccc9cb5e4cdff82a0302c4dc5` 和 `33a5b640c0e6da6aaf5e815564c30f9754cb77b7fea06e6e9979b85fefc870c1`。批次 `disc_ff6e6783bc7745a88a06f7b06c6fb5ec` 新增插件版本行 2，批次 `disc_9cda10f9e5dd477fbebfbc2c7b3c67e7` 记录 `1.0.0` 升到 `1.1.0` 并保留六个能力引用。批次 `disc_caacdaa29e5545af9a9838b95648dda9` 重扫旧版，新增、变更及移除均为空。

12 号台账 25，候选 `8127ab531696077074eefe5009f6dc8493f9a8dd`。本机临时 PostgreSQL、Authority、App Management、Skill Registry 和 Gateway 位于仅回环的独立 Linux 网络命名空间。按本机合成 EX-10 回执装载两个已解析包版本和一个待解析版本。回执对应发现与授权传输，正式 `platform-docs` 仍由事项 24 交接。

| 验证 | 实测 |
| --- | --- |
| 服务票据 | 发现执行器使用真实 `skill` 客户端签发只读 workload 票据，App 依据票据绑定的租户读取固定包版本。精确版本 200。原票换版本 403，重复版本参数 400，普通门户令牌拒绝，另一个租户 404，非 `skill` 服务请求签发 403。响应只含版本标识、摘要及精确技能 pin |
| 首次发现 | `disc_fbb390b0367f4971a69a62bbbd6eaf95`。`1.0.0` 产生一项新增，能力引用和摘要与源回执一致 |
| 普通升版 | `disc_355c522ff2284c6e925c6a32d22f6f1e`。`1.1.0` 产生版本差异，`previousVersion=1.0.0` |
| 旧包重扫 | `disc_b8fddf24912445af8a37ad4f1914875e`。变更三组均为空，PostgreSQL 当前版本保持 `1.1.0` |
| 发布门负例 | 未解析来源批次 `disc_11dfe992d97b425eb3634904af7d2f2d` 失败且保留上一目录，规则码 `CAPABILITY_BINDING_REQUIRED`。浮动版本注册 400，同租户非管理员操作 403 |
| 演示隔离 | 正式环境的 `REGISTRY` 夹具路径批次 `disc_54418f8b17504fad8adc98a3fe3cf868` 返回 `PLUGIN_SOURCE_ADAPTER_UNAVAILABLE`，未生成演示版本 |

定向命令为 `mvn -o -B -ntp -pl skill-registry -am -Dtest=CapabilityPackageSourceCallsTest,CapabilityPackagePluginClientTest,PluginDiscoveryExecutorTest,PluginDiscoveryWiringApiTest -Dsurefire.failIfNoSpecifiedTests=false test`。共 20 项通过，零失败、异常或跳过。PostgreSQL 定向覆盖同一固定包版本内容冲突回滚和重复扫描。Java 正式链由同一候选的独立 JDK21 构建供启动，包构建通过。

原始输出在 `.local/b1/capability-source-maven.log` 和 `.local/b1/capability-source-recovery-http.log`。后者 SHA-256 为 `53a5e611a7d738c0d83fb85c557afeee1e82eb922a55509277b5a0eb1d70d2c1`。此前专用 WSL 读写异常时的失败回执仍附于本机记录。此次复验在 D 盘新建的独立本机环境完成。
