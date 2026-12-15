# SQLite 本机在线备份回执

2026-12-15，Codex 在本机验证事项 13 的备份入口。备份使用 SQLite Online Backup API，源连接只读。完成后校验快照完整性，再原子发布单个 SQLite 文件，回执记录发布标识和文件 SHA-256。业务状态与发布信任分开保存。

- WAL 用例在保持写连接打开的情况下提交一条记录，并确认主文件单独复制时读不到该记录。在线备份包含这条已提交记录。原库继续写入后，重新使用相同输出路径被拒绝，原快照字节和读回内容保持一致。
- 本机 CLI 用 [宿主端到端用例](m2-local-host-20261215.md)实际生成的数据库导出快照。用独立连接核对两个合成会话和一条成功运行，SQLite `integrity_check` 返回 `ok`。输出为 49152 字节，SHA-256 为 `sha256:cab9fe73f702cd6dec9a0760a2490e71df701e74e8d6b28937645cd8ded5bf8d`。
- `mvn -o -B -ntp -pl agent-standalone -am verify` 通过。Bundle 25 项，内核 7 项，独立运行时 11 项。备份不发起模型或业务工具请求。

```sh
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar backup --config runtime.yaml --output snapshot.sqlite
```

## 本机恢复

使用[本机宿主夹具](m2-local-host-20261215.md)的实际会话和运行记录，在只保留回环网卡、没有路由的命名空间复验。

- 在仍有未 checkpoint 事务时备份，快照包含已提交的测试行。后来写入的另一条记录只保留在原数据库。恢复后 SQLite 为 WAL 模式，通过完整性检查并读回实际成功运行，原数据库依然可核对。
- 先以尚未核对的模拟写操作验证恢复拒绝。完成核对后，错误 SHA-256 也被拒绝，两次拒绝均保持原状态。成功恢复保留了已核对的写操作记录。服务仍运行时恢复被拒的用例由 Java 测试覆盖。
- 快照 SHA-256 为 `sha256:2e345dc6ea657b084cfc34ddbd92d3c816cfa64e19e8346f1c28262d4cbc0389`，归属测试发布 `sha256:571690a703a68f6da871c16da1bc222ec60df40108f060b7363a94043c3ee6b9`，此处使用签名的宿主测试包。
- Java 21 重新运行 `mvn -o -B -ntp -pl agent-standalone -am verify`，Bundle 25 项、内核 7 项、独立运行时 20 项，合计 52 项通过。备份生成后吊销发布密钥的反例会拒绝恢复，较早的信任清单也无法重新启用。契约检查通过。

## 本机跨发布升级与回滚

2026-12-15，事项 13 使用 Java 21 对本机独立运行时的整合候选执行安装、启动、排空、升级和回滚。候选在 `ea3618df` 基线上包含同轮 M2 实现。实际使用的 CLI SHA-256 为 `19f24b8eda941cd03a9125421d42e60c2016d75f3cf59328265a2a4cf5abaf65`。两个签名测试包来自同一合成应用，故障注入只访问本机回环模型桩。E2 保持隔离。

| 交付 | `releaseId` | 归档 SHA-256 |
| --- | --- | --- |
| 原发布 | `sha256:57024bb24e578ad74ea9aa414dee8b892c4d9ba082c44e08b83ea3b61af768c9` | `sha256:10312dbd3c4284fdea28ff3c365c8fe7bce0bfe760e0600b7d9f551517127f71` |
| 下一发布 | `sha256:f7744509f61fbb3f9ad1dcb38abcd215663ea58c85cdf6da42fd3a00c1dc1aeb` | `sha256:cbb5df85785ea393466a86cc713853c6b583196666268ec22abdaf0677a65fbc` |

| 本机过程 | 已验证的结果 |
| --- | --- |
| 与在途轮次并发升级 | 模型桩延迟返回，新升级命令以 `--drain-seconds 0` 触发 `READ_ONLY_TIMEOUT`，在途计数为 1。受保护的 HTTP 新建请求返回 503，旧会话详情仍可读。模型返回后旧轮次完成，重试得到 `READY_TO_STOP`。 |
| 候选启动自检失败 | 停止旧进程后，模型桩对候选只读自检返回 401，升级返回 `MODEL_AUTH_FAILED`。原发布、原数据库和只读阶段以前的会话仍可核对，维护状态恢复为 `ACCEPTING`。 |
| 跨发布迁移和启动 | 放行自检后重新升级，候选进程可通过 HTTP 查到原发布的已完成轮次。运行记录保留其原 `releaseId`，新会话在候选发布内建立。 |
| 还原配对快照 | 把本机已签信任清单从版本 1 更新为 2，再执行 `rollback` 和启动。配对原发布、原会话恢复，升级后新建会话查询返回 404，当前信任仍为 2。 |

`mvn -o -B -ntp -pl agent-standalone -am verify` 通过 Bundle 25 项、执行内核 7 项、独立运行时 39 项。安装与备份专项合计 12 项。专项还覆盖无运行进程时将未落账派发转为结果未知、核对前拒绝升级或恢复接收、迁移失败保留原指针、仅上一签名密钥被吊销时拒绝回滚，以及只读自检期间发生信任变化时复核失败。已核对的写入在跨发布切换后继续可查，回滚维持部署级写库的事实。

本机记录见 `.local/m2/maintenance-integration-maven.log`、`.local/m2/maintenance-live-process.log`，脚本为 `.local/m2/verify-maintenance-live.py`。正式共同验收按 12 号台账回填。
