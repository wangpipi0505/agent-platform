# M3 full 签名发布切换、计划模式及外层宿主回执

2026-12-15，在本机 WSL 独立的回环网络、PostgreSQL 16.16 和确定性模型上完成。运行时无平台连接和真实业务写入。正式 `um-assistant@3` 的同包 V004→V005、旧服务恢复及已受权写入的只派发一次见[同包切换](m3-full-cutover-rollback-20261215.md)。本回执的跨发布使用本机签发的两个维护测试版本。

| 验收 | 真实 CLI 与 HTTP 结果 |
| --- | --- |
| 跨发布候选 | 在旧发布完成请求后停止服务并备份。新配置模型自检模拟 401，返回 `MODEL_AUTH_FAILED`，目标数据库保持未准备状态。原可信发布与原数据库重新启动后，能读取原运行并处理追加的新请求。 |
| 成功切换 | 停止原实例并重新备份，到不同空专库执行 `full upgrade-candidate`。候选返回 `UPGRADE_CANDIDATE_VERIFIED`，旧 Bundle 不能启动该目标专库。新版本读取两次旧运行并保留原标识。在同一会话接续的第三次请求使用新 `releaseId`。 |
| 快照与写账 | 对真实专库及真实签名归档运行 4 项自动化，零失败、零异常或跳过。跨发布快照保留原任务、审批、已生效写账和会话。结果未知或未结案的候选保留隔离标志，原服务和新服务均拒绝使用该候选库。用 `verify-full` 核对 PostgreSQL 服务端证书。 |
| A16 | 用同机制复跑 off 与 auto 的两份独立签名测试包。off 直接完成且无计划事件。auto 出现 `plan/ready`、`plan/approved` 后自动完成。正式 CHAT 和签名 FLOW 的 confirm 与独立写审核另有实际回执。 |
| A17 | 在另一个本机 HTTP 端口架设受信宿主代理。缺宿主认证得到 401，绕过宿主直连源端口得到 403。授权请求附带伪造 `X-User-Key` 和转发 IP 时，宿主覆盖后可读真实所有者的会话。SSE 用原游标续读到 `turn/end`。 |

跨发布日志为 `.local/m3/full-cross-release.log`，SHA-256 `c585f6f26bdf36edd0a664cd99e6eda05cf32877f7f8d56818d70e66746d177e`。外层宿主及自动计划复跑见 `.local/m3/full-auto-host.log`。4 项 PostgreSQL 测试复跑见 `.local/m3/full-upgrade-candidate-pg.log`，SHA-256 `d121122cb8b269712f2a5ab736b87565a01d6e8ade2d3c6af367b4778f984acd`。前置失败修复了测试夹具漏执行模型连测保存和稳定错误码预期，随后新专库整轮通过。

本机验收保留 11 号已冻结的 Graph v1.0 范围，正式 FLOW 历史版本缺失时使用真实签名的测试包，也保留 full 比 lite 多出的模型路由观测帧。目标候选只在独立专库准备，流量由受权宿主调度。全程未访问和改动 E2。
