# lite 独立运行时安装配置

安装使用签名 Bundle、随附文件、发布信任清单和分离签名。部署方在独立渠道取得根公钥。以下路径相对 `runtime.yaml` 所在目录解析。

```yaml
tenant: local-v12
profile: lite
runtimeRoot: ./runtime-data
trust:
  rootPublicKey: ./trusted/root.pub
  stateDir: ./trusted/state
```

先更新本地信任，再按 M1 的归档 SHA-256 和 `releaseId` 安装。配置文件、运行时状态、信任状态均由部署方管理。

```sh
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar trust-update --config runtime.yaml --trust-list release-trust.json --trust-signature release-trust.sig
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar install --config runtime.yaml --bundle bundle.tar.zst --release-id "$RELEASE_ID" --archive-sha256 "$ARCHIVE_SHA256"
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar check --config runtime.yaml
```

归档和签名目录入口使用同一验包链。随附文件默认位于 Bundle 的父目录，也可用 `--delivery-root` 指定。目录交付缺少归档 SHA-256，按签名清单核对各文件。台账所锁定的归档仍必须提供交接回执里的两个标识。

安装先验证来源和信任，在同一文件系统的独立暂存目录复制交付材料，初始化 SQLite WAL，再复验所复制的文件和 SQLite 完整性。通过后原子移动暂存目录并更新 `active.json`。重试同一份交付时核对原状态和摘要。若在搬移目录后、更新指针前中断，重试重新验证已落盘的目录并激活。运行时已绑定一份应用时，拒绝第二个应用。已有应用的升版交由带状态备份及确认队列处理的升级流程。

`check` 通过当前信任重新校验已安装交付物和 SQLite 归属，适用于 CLI 启动前核验。撤销发布密钥或更换交付材料时返回拒绝。信任状态与签名归档及业务状态分开保存。

实际用例及交接 SHA-256 见 [本机安装回执](../../docs/evidence/standalone-agent-release/m2-local-install-20261215.md)。

## 同一发布的 lite 会话快照恢复

```text
agent-runtime backup --config runtime.yaml --output snapshot.sqlite
agent-runtime restore --config runtime.yaml --snapshot snapshot.sqlite --sha256 sha256:<备份回执中的摘要>
```

恢复前停止该独立运行时并完成所有写操作核对。恢复按当前信任清单验证已安装 Bundle，再校验快照摘要、租户、应用、发布标识及 SQLite 格式。候选数据库在新文件名下以 WAL 模式打开并通过检查后，才切换当前会话数据库指针。原数据库及其日志文件保留。部署目录的写操作记录和信任材料沿用当前状态。

## 跨版本升级和回滚

维护命令从本机运行。这里的 `agent-runtime` 表示独立运行时的 CLI。

```text
agent-runtime upgrade --config runtime.yaml --bundle next/bundle.tar.zst --release-id <下一发布ID> --archive-sha256 <下一归档SHA-256>
agent-runtime maintenance-status --config runtime.yaml
agent-runtime write-status --config runtime.yaml
agent-runtime rollback --config runtime.yaml
agent-runtime maintenance-resume --config runtime.yaml
```

1. 用交接回执核对待升级包。升级会先核验新包及当前信任清单中的上一包，随后暂停接收新的会话、任务、轮次和写派发。已有会话及事件仍可读取。
2. 排空默认最多等待 120 秒，可用 `--drain-seconds` 改为该次运维窗口。收到 `READY_TO_STOP` 后，通过本机服务管理方式正常停止旧进程，再执行同一条命令。服务已经停机时，可直接执行该条命令。只有拿到安装实例的独占运行锁后才复制状态和切换发布。
3. `READ_ONLY_TIMEOUT` 和 `READ_ONLY_RECONCILIATION` 会持久化只读状态。查询派发与核对记录，依只读回执或受权人工证据完成核对，再继续同一维护操作。此前已派发但进程中断的操作按结果未知处理。需要结束维护并继续运行原版本时，使用 `maintenance-resume`，该命令会检查当前交付物及未核对的写入。
4. 升级用 SQLite Backup API 保存上一发布的快照及校验值。迁移只处理新文件，保留历史运行的发布标识。签名、状态和只读自检通过后，原子切换活动发布。迁移或自检失败时继续使用原包和原库。旧包仍符合当前信任并可用时，自动恢复其接收状态。收到 `UPGRADED` 后启动独立服务，再核对活动发布和业务读请求。
5. 回滚沿用同样的停接、排空和核对流程，从成功升级时登记的上一 Bundle 和配套快照恢复。收到 `ROLLED_BACK` 后重新启动并核对状态。快照校验或上一包按当前信任清单验签失败时拒绝切换。

会话快照存放在部署目录的 `checkpoints/`，已派发业务操作的核对记录在独立的部署级写库。切换发布或会话快照时沿用当前信任清单与写记录。升级命令对同一已生效发布可重试。进程在活动指针切换后中断时，重试同一维护命令会复核活动状态并完成解除停接。

## full 的 PostgreSQL 16 准备

full 使用独立的 PostgreSQL 16 数据库。随包初始化的单实例与部署方提供的实例使用相同连接字段。外接实例先创建专用数据库及有权初始化该数据库的运行账号。每一个数据库绑定一个部署租户和应用，业务表的固定 Schema 为 `agent_runtime`。

```yaml
tenant: local-v12
profile: full
runtimeRoot: ./runtime-data
trust:
  rootPublicKey: ./trusted/root.pub
  stateDir: ./trusted/state
postgres:
  host: postgres.customer.example
  port: 5432
  database: standalone_agent
  user: standalone_runtime
  secretRef: file:./secrets/postgres-password
  sslMode: verify-full
  sslRootCert: ./trusted/postgres-ca.pem
```

连接默认使用 TLS 和主机身份校验，端口默认 5432。`sslRootCert` 是配置目录下的 CA 文件路径。仅本机隔离验证可在回环地址显式指定 `sslMode: disable`。凭据由部署方使用 `file:` 或 `env:` 引用提供。

```sh
agent-runtime full prepare --config runtime.yaml --bundle bundle.tar.zst \
  --release-id "$RELEASE_ID" --archive-sha256 "$ARCHIVE_SHA256"
agent-runtime full check --config runtime.yaml --bundle bundle.tar.zst \
  --release-id "$RELEASE_ID" --archive-sha256 "$ARCHIVE_SHA256"
```

两个命令先按当前信任和 full 档能力核对归档及双摘要，再连接专用 PG。空库初始化在一个事务内完成，重复准备同一部署和发布时复用已核对的元数据。`full prepare` 返回 `PREPARED` 表示数据库准备完成。`full check` 返回 `VERIFIED` 表示只读复核已登记的部署、Schema 及本次签名包一致。

准备本机模型后从同一归档启动。对同一数据库启动两个实例时，每个实例使用自己的 HTTP 监听端口及运行配置文件，保留相同租户、签名包和 PostgreSQL 绑定。

```sh
agent-runtime full model-apply --config runtime.yaml --bundle bundle.tar.zst \
  --release-id "$RELEASE_ID" --archive-sha256 "$ARCHIVE_SHA256" --settings model-connections.json
agent-runtime full start --config runtime.yaml --bundle bundle.tar.zst \
  --release-id "$RELEASE_ID" --archive-sha256 "$ARCHIVE_SHA256"
```

任务和发布内的会话、计划及 SSE 使用原 API。受权的宿主可以用同一任务请求号向另一实例重提并按原游标续读。写操作使用受租约保护的 full 任务入口，审批与结果核对以 PostgreSQL 记录为准。受权操作员使用 `full write-pending`、`full write-confirm`、`full write-submit` 或 `full write-reconcile`，同样提供上述签名包和双摘要。确认或核对已生效结果的材料详情见[作业及确认契约](full-task-journal.md)。


full 的诊断命令与 lite 使用相同的 CLI 入口和档位。向 `diagnose list`、`show`、`export`、`import-conclusion` 及 `logs purge` 同时提供 `--bundle`、`--release-id` 和 `--archive-sha256`，从当前可信交付物和专用 PG 确定操作范围。full 的运行事件、确认摘要和已留存的诊断证据由同一专库共享。每个实例的监听端口和配置文件路径可以不同，诊断配置内容需一致。首次启动的授权策略摘要被记录为本部署的策略，其他节点或导出 CLI 的同段配置发生偏差时，诊断采集或导出拒绝使用该配置。业务请求继续按原授权路径运行。

完成运行时，采集器按运行 ID 从 PostgreSQL 读取结构化轨迹和写确认事实，记录到有界证据区。已提交终态后进程突停时，导出可在短暂等待后从当前证据保留范围内补取已持久的轨迹。进程记忆中尚未留存的私有工具正文可能缺失。任何档位都执行已部署策略、凭据清理、文件摘要及启用的签名校验。支持显式清理与继续留存。业务备份的范围见[快照契约](full-postgres-snapshot.md)。
