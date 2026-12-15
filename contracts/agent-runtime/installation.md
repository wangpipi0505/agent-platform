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
