# full 独立版升级与失败退回

本流程适用于同一签名发布下的 full 运行时与 PostgreSQL Schema 升级。验证路径为 V004 至 V005。源库和候选库绑定相同的租户、应用、`releaseId` 与归档 SHA-256。变更 `releaseId` 的流程见本文末节。[数据库快照契约](../../contracts/agent-runtime/full-postgres-snapshot.md)

## 切换准备

1. 保留当前 CLI、运行配置、签名 Bundle、交接双摘要和原专库。候选使用不同名称的空专库、独立运行目录及维护监听端口。按正式部署方式管理新旧服务并关闭旧服务的自动重启。新旧配置都指向部署方维护的同一个当前信任状态目录与根公钥。
2. 用旧 CLI 执行 `full check`，核对当前可信时间窗内的发布、归档、专库和现有 Schema。保存返回的信任版本。通过系统凭据管理器向原生客户端提供 `PGPASSFILE`，或由本次维护进程环境提供 `PGPASSWORD`。带外 PostgreSQL 使用 `verify-full` 并设置 `PGSSLROOTCERT`。回环独立实例可以使用 `disable`。
3. 由宿主管理入口对全量实例暂停新会话、轮次、任务和写入提交，开放原运行、状态及事件读取。等待已受理的请求自然完成。本地已授权运维可以按原任务完成确认或核对。持有旧服务实例清单和入口切换权限的人记录摘流时间及准备回执。

以下命令中的 `previous_cli`、`previous_config`、`next_cli`、`next_config`、`bundle`、`release_id` 和 `archive_sha256` 均由此次交接收据与运维环境提供。`snapshot_cli` 采用支持来源 Schema 且提供 full 快照命令的运行时 CLI。旧版已经具备这些命令时可使用同一 CLI。随附制品放在单独目录时，在对应 CLI 命令追加 `--delivery-root`。

```sh
java -jar "$previous_cli" full check --config "$previous_config" --bundle "$bundle" \
  --release-id "$release_id" --archive-sha256 "$archive_sha256"

sh check-full-cutover.sh --host "$source_host" --port "$source_port" \
  --database "$source_database" --user "$source_role" --tenant "$tenant" --app-code "$app_code" \
  --release-id "$release_id" --archive-sha256 "$archive_sha256" \
  --sslmode "$source_sslmode" --wait-seconds 120
```

| 预检回执 | 处置 |
| --- | --- |
| `READY`，退出 0 | 只读事务核对绑定及数据库中未结案任务、运行和派发计数。按实例清单正常停止所有旧进程，确认源端口退场、旧进程无自动重启、部署维护动作停止，再用同一预检命令复查。 |
| `DRAIN_PENDING`，退出 75 | 有排队、运行、等待授权的任务、会话轮次，或仍在等待回执的派发。保持宿主只读入口，用旧实例完成已受理事项。排空窗口超时后保留现场，记录阻塞项。 |
| `RECONCILIATION_REQUIRED`，退出 75 | 用旧 CLI 的 `full write-status` 与 `full write-pending` 查明未知派发，按工具只读回执或人工证据，通过 `full write-reconcile` 或签名回执提交结果。按原请求完成剩余任务后重跑预检。 |
| `DEPLOYMENT_MISMATCH`，退出 77 | 复核数据库 DSN、租户、应用、双摘要、主从属性与 PostgreSQL 16。成功复核前保持入口停接。 |

此检查只返回数据库当次读取的持久化事实。宿主持续维持停接，运维按实例清单确认关闭，覆盖两次检查与快照之间的并发窗口。等候之外的无效参数或数据库读取错误均视为阻塞。[写确认与核对契约](../../contracts/agent-runtime/full-task-journal.md)

## 快照、试启动和激活

1. 从已经排空和停机的源库生成一致性快照，单独记录回执 SHA-256。快照覆盖会话、运行、任务、检查点、确认和派发。保留原专库及签名发布，供预激活失败后恢复服务。
2. 使用能核验源 Schema 的快照 CLI 将快照恢复到目标空库。候选 CLI 只对目标库执行 `full prepare` 和 `full check`。比较源与候选的任务、确认、派发状态和跨库元数据，并保存新旧 Schema、备份时间及目标库名。
3. 用候选配置私下启动服务，模型自检成功并监听后，使用已授权宿主在维护端口读取已有会话、终态及工具账本，核对预检和写入计数。入口保持停接。实际业务工具写入留到激活后的新授权请求。
4. 只有候选签名、Schema、写账本、模型自检和宿主读均通过时才调整宿主上游并恢复新请求。用一条新受权请求确认路由，并记录该时点的版本、目标库名及回执位置。

```sh
java -jar "$snapshot_cli" full backup --config "$previous_config" --bundle "$bundle" \
  --release-id "$release_id" --archive-sha256 "$archive_sha256" --pg-bin "$pg_bin" --out "$snapshot_dir"

java -jar "$snapshot_cli" full restore-candidate --config "$previous_config" --target-config "$next_config" \
  --bundle "$bundle" --release-id "$release_id" --archive-sha256 "$archive_sha256" \
  --pg-bin "$pg_bin" --snapshot "$snapshot_dir" --receipt-sha256 "$receipt_sha256"

java -jar "$next_cli" full prepare --config "$next_config" --bundle "$bundle" \
  --release-id "$release_id" --archive-sha256 "$archive_sha256"
java -jar "$next_cli" full check --config "$next_config" --bundle "$bundle" \
  --release-id "$release_id" --archive-sha256 "$archive_sha256"

java -jar "$next_cli" full start --config "$next_config" --bundle "$bundle" \
  --release-id "$release_id" --archive-sha256 "$archive_sha256"
```

## 候选在激活前失败

1. 在宿主维持停接，停止所有候选进程，保留候选库、迁移或自检日志。用当前信任文件和旧 CLI 重新验证旧配置与原签名包。
2. 原库可用时，核对原库状态与停机记录，再启动旧配置。若原库不可用，用快照 CLI 和备份回执把快照恢复到另一空专库。根据现场账本核对快照之后的派发，完整核验后才以替换库启动旧服务。
3. 从维护入口读取已有运行、确认及写账本，并实测新受权请求。确认正常后重新开放旧宿主入口。再次尝试升级时重新排空并捕获新快照，纳入旧服务恢复后已接收的记录。

`trust-update` 拒绝无效签名后，继续按最后一次有效的当前信任清单核验。当前可信清单已撤销旧包签发键、清单过期或无法验证时，保持停接并处理信任事故。恢复数据库时保留现行信任文件。候选已接收真实业务后，以最新派发与结果证据为准。直接使用切换前快照会遗漏候选随后接收的记录，必须完成核对并验证相容的恢复路径才能开放入口。

## 变更签名发布的候选恢复

发布升级仍从已摘流、已排空并停止旧实例的源库备份。新旧发布需同租户同应用，各有独立的双摘要，均使用当前部署方的同一可信清单。执行下列命令前保留原 CLI、归档、配置和原专库。

```sh
java -jar "$next_cli" full upgrade-candidate --config "$previous_config" --target-config "$next_config" \
  --bundle "$previous_bundle" --release-id "$previous_release_id" --archive-sha256 "$previous_archive_sha256" \
  --candidate-bundle "$next_bundle" --candidate-release-id "$next_release_id" --candidate-archive-sha256 "$next_archive_sha256" \
  --pg-bin "$pg_bin" --snapshot "$snapshot_dir" --receipt-sha256 "$receipt_sha256"
```

候选模型和连接先通过只读自检，再向不同名称的空专库恢复快照。存在未完成任务、未结束运行或未结案写入时，恢复副本保留在隔离状态，原发布和新发布都无法从该候选库启动。完成核对后应重新拍摄源库快照，并使用新的空专库构建候选。两份归档及当前信任在写入新的候选发布绑定之前重新核对。只有已结案的目标专库在同一事务内清除隔离标志并提交新的发布绑定。历史运行依然引用它们原签名发布。

`UPGRADE_CANDIDATE_VERIFIED` 仅表示候选库可使用。随后启动候选维护入口，验证现有会话、账本和获准的请求。激活前失败时按上节流程继续使用旧 CLI、旧签名归档和原专库。激活后有新业务时按最新账本核对，再决定回退和数据承接。
