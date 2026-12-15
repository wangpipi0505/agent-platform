# SQLite 本机在线备份回执

2026-12-15，Codex 在本机验证事项 13 的备份入口。备份使用 SQLite Online Backup API，源连接只读。完成后校验快照完整性，再原子发布单个 SQLite 文件，回执记录发布标识和文件 SHA-256。业务状态与发布信任分开保存。

- WAL 用例在保持写连接打开的情况下提交一条记录，并确认主文件单独复制时读不到该记录。在线备份包含这条已提交记录。原库继续写入后，重新使用相同输出路径被拒绝，原快照字节和读回内容保持一致。
- 本机 CLI 用 [宿主端到端用例](m2-local-host-20261215.md)实际生成的数据库导出快照。用独立连接核对两个合成会话和一条成功运行，SQLite `integrity_check` 返回 `ok`。输出为 49152 字节，SHA-256 为 `sha256:cab9fe73f702cd6dec9a0760a2490e71df701e74e8d6b28937645cd8ded5bf8d`。
- `mvn -o -B -ntp -pl agent-standalone -am verify` 通过。Bundle 25 项，内核 7 项，独立运行时 11 项。备份不发起模型或业务工具请求。

```sh
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar backup --config runtime.yaml --output snapshot.sqlite
```

此项覆盖在线备份和文件复验。整库恢复、升级排空及含副作用核对记录的回滚按 11/13 的共同用例后续验收。
