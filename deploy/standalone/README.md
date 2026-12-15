# full 独立版随包初始化 PostgreSQL 16

适用于本机 Linux，或在同一 WSL 发行版内运行 PostgreSQL 和独立版 Java 服务。离线安装介质需提供适配目标系统的 PostgreSQL 16 原生工具和运行库。初始化脚本使用已安装的工具、`setsid` 和本机文件。开发验证使用 WSL 的 PostgreSQL 16.16。

## 新建本机单实例

用计划拥有数据库文件的普通系统账号执行。把状态目录和凭据放在该账号控制的本地 Linux 文件系统上。状态目录的父目录需已存在。密码采用单行且首尾没有空白的值，首次初始化可选下列任一种来源。

- `--password-file` 读取同一账号拥有且权限为 `0400` 或 `0600` 的普通文件。运行时可引用同一个文件。
- 省略 `--password-file` 时读取由操作者注入的 `AGENT_FULL_POSTGRES_PASSWORD`。运行服务时由部署环境注入同名变量。

```sh
sh init-full-postgres.sh \
  --state-dir /var/lib/agent-full/instance \
  --port 55432 \
  --database agent_full \
  --role agent_full \
  --password-file /var/lib/agent-full/runtime-db.secret
```

可用 `--pg-bin-dir` 指向离线介质的原生程序目录，默认使用 `pg_config --bindir`。省略端口时使用 `5432`。脚本仅接受新的状态目录，初始化失败后保留已创建的目录和受限日志供核对。为 Unix 套接字选择简短的状态路径。

实例监听 `127.0.0.1`。应用数据库所属角色通过 SCRAM-SHA-256 登录，无超管、建角色、建库和复制权限。系统账号通过私有 Unix 套接字管理实例。`data` 为 PostgreSQL 数据目录，`s` 为私有套接字目录。

## 准备签名发布的数据库状态

将下列片段放入已有 full 配置，并填入部署租户、运行根目录和交接用信任材料。此示例对应本机回环实例。部署方提供的实例沿用同一字段，由 `verify-full` 校验服务端证书和主机名。[安装契约](../../contracts/agent-runtime/installation.md#full-的-postgresql-16-准备)

```yaml
profile: full
postgres:
  host: 127.0.0.1
  port: 55432
  database: agent_full
  user: agent_full
  secretRef: file:/var/lib/agent-full/runtime-db.secret
  sslMode: disable
```

用交接收据中的 `releaseId` 和归档 SHA-256 运行 `full prepare`。命令先验签再连接数据库。返回 `PREPARED` 后可运行 `full check`，核对相同交付物和专用 schema。两个命令复用同一份准备回执。运行时的启动与激活由其对应入口完成。

```sh
java -jar agent-standalone-cli.jar full prepare --config runtime.yaml --bundle bundle.tar.zst \
  --release-id "$bundle_release_id" --archive-sha256 "$bundle_archive_sha256"
java -jar agent-standalone-cli.jar full check --config runtime.yaml --bundle bundle.tar.zst \
  --release-id "$bundle_release_id" --archive-sha256 "$bundle_archive_sha256"
```

用原系统账号管理现有实例。脚本以一次性初始化为入口，服务重启复用现有状态目录。

```sh
pg_ctl -D /var/lib/agent-full/instance/data -m fast -w stop
pg_ctl -D /var/lib/agent-full/instance/data -l /var/lib/agent-full/instance/postgres.log -w start
```
