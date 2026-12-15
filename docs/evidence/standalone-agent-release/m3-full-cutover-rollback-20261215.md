# M3 A11 full 升级与失败退回本机验收

2026-12-15。在本机 PostgreSQL 16.16 和 Java 21 验证同一签名 `um-assistant@3` 的独立运行时及 Schema 升级。源 V004 来自 `d83b9df0`。候选为同一优化分支的 V005 诊断迁移快照。旧启动与回退均用原 V004 CLI。快照与候选恢复由已经验收的 V004 快照 CLI 执行。各运行时、宿主入口、模型场景桩和业务工具计数桩都位于仅有回环接口的 WSL 网络命名空间，IPv4 和 IPv6 路由数为 0，数据库监听 `127.0.0.1:55494`。同一 Bundle 的外部 `deepseek-flash` 正常调用已有独立本机回执。[前序 full 接管](m3-full-session-handoff-20261215.md) · [快照及候选恢复](m3-full-postgres-snapshot-20261215.md)

| 锁定输入 | SHA-256 |
| --- | --- |
| `releaseId` | `8c8f0e13c0c54529991260b6a4deeb29ff248fbcbd55b387ebef707de5e79e14` |
| Bundle 原始归档 | `2000a19909803253debb2f3a3cf63edb126f91e46cc18e23f1f722a01ef121b5` |
| V004 运行 CLI | `3e546ce007166a35161cc79495634120f3b0d6b8c85c70f7741defeeb83cc95a` |
| V004 快照 CLI | `89ce004f8c27444a1e6fa09ebf63d5203d1d5e191a9c2e47a9033f0679e58403` |
| V005 候选 CLI | `e60778f66f30045d5a4f112af1dc94f8adc3818da3e29147bba9e6601744b799` |
| 首次快照回执 | `911bf004ae1651954f505593f5978ab20f0553b8f76385b0f15add4fbe2f0222` |
| 旧服务复开后重新生成的快照回执 | `6a7ee3c4af9f62618cfc3b67a57fa60c9b6041a9e02529e5459018f0ccedcb7e` |

## 实测结果

| 验收 | 观测结果 |
| --- | --- |
| 双实例与宿主摘流 | 两个 V004 进程访问同一原专库。另一实例可读已完成对话。宿主停接时新会话 HTTP 503，既有运行继续 HTTP 200。 |
| 在途派发与人工核对 | 本地工具收到一次写入并延迟返回，预检在限定窗口返回 `DRAIN_PENDING`，计数为在途 1。模拟已写入后的回执中断，入账后预检返回 `RECONCILIATION_REQUIRED`，结果未知 1。用带结果摘要的受权签名回执核对 `APPLIED`，同一任务在原环境接续并完成，桩未收到重复派发。 |
| 停机与状态快照 | 写入及现存任务归零后预检返回 `READY`。停止两个旧进程并确认端口均关闭，再读回 `READY`。错误归档绑定返回 `DEPLOYMENT_MISMATCH`。恢复到原库返回 `FULL_SNAPSHOT_SAME_DATABASE`，已有运行 Schema 的候选库返回 `FULL_SNAPSHOT_TARGET_OCCUPIED`。空专库恢复后逐项比较会话、轮次、确认、派发、任务和检查点。 |
| 信任拒绝 | 篡改签名的 `trust-update` 返回 `TRUST_SIGNATURE_INVALID`。使用损坏信任状态的候选启动返回 `TRUST_STATE_INVALID`，候选端口关闭，原业务数据与恢复后的 V004 候选状态均可核对。三份现行信任目录文件摘要一致，原服务复开时重新取得信任版本 1。 |
| 迁移故障 | 在故障候选专库的真实 V005 DDL 已创建第二份诊断表时注入错误。准备命令返回 `FULL_POSTGRES_BOOTSTRAP_FAILED`，事务回滚到 V004，诊断 Schema 变更无残留。原库及恢复的业务账本摘要相同。 |
| 模型自检失败 | 另一候选成功迁移到 V005，业务状态仍与原快照逐项一致。启动时调用独立模型自检端点并收到 HTTP 503，返回 `MODEL_HTTP_FAILED`，候选端口未监听。 |
| 退回旧服务并恢复请求 | 使用原配置、同一签名包、当前信任及原一致专库重新启动 V004。原对话、写任务和写账本可读，新受权请求成功。原现场结束时只有 1 次模拟写，结果未知和在途均为 0。 |
| 重新快照后成功升级 | 旧服务开放期间接收的新记录纳入第二份快照。换独立空库恢复，再用 V005 准备并检查，同一发布及双摘要保持一致。受权用户读取新旧记录成功，跨用户访问返回 404。宿主切换后新请求跑通，写账本仍是 0 在途、0 未知，整个演练业务桩只收到首次 1 次写。 |

这份回执覆盖 V004 至 V005 的运行时与数据库变更。不同 `releaseId` 的 Bundle 切换应以独立的目标发布绑定、冻结业务数据承接及候选回执核验。[现场运行手册](../../../deploy/standalone/full-cutover.md)

## 复验索引

`deploy/standalone/check-full-cutover.sh` 的 shell 语法检查通过。隔离入口 `.local/m3/full-cutover/run.sh` 启动一次性 PostgreSQL，准备测试凭据并带本次签名包运行 `prove.py`。两套 CLI 都在私有源码快照与离线 Maven 缓存中构建。快照 CLI 复用已通过 A11 备份演练的 V004 成品。

- `acceptance.log` SHA-256 为 `f09eb83b931ced16e2105306d6056e78cd8a9cc306b907dccd093e547d4faa3c`。
- `prove.py` SHA-256 为 `fd59a7dff597c2dd78184b9e390e512721efa2d7588d1f315d536a6b22d954ef`。
- `run.sh` SHA-256 为 `439f7b66cfd75f7cfa661febf030ffac118c9b5c4325ee9c8aca596cd4eef452`。
- `red-gate.log` 记录旧流程在排空检查入口缺失时的失败。初轮真实夹具调整了已签技能的对象参数。后续在 V004 专用快照 CLI 上执行备份，并将故障内容放在允许的运行 Schema 后再次完整复跑。

```sh
unshare --net sh .local/m3/full-cutover/run.sh "$repo"
```
