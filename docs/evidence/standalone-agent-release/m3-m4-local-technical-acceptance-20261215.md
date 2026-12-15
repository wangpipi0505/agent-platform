# M3 与 M4 本机技术签收

2026-12-15。候选 `d51dcd11c24f8ac334338c91ebb51f46fb08690a`，分支 `feature/offline-agent-release-upgrade`。基于 M2 本机签收 `c6c52939551cbb005a920f2b219ca42b3d99a25a`。正式 `um-assistant@3` 归档仍使用原 `releaseId` 和归档 SHA-256，完整值见 [M2 交接](m2-local-technical-acceptance-20261215.md)。

| 阶段 | 本机核验 |
| --- | --- |
| M3 事项 14 | 同一正式包在 PostgreSQL 16.16 完成长任务、检查点、双实例和签名写确认。外部 `deepseek-flash` 与本机工具桩实推，独立回环再跑同包。实际 SQL 和进程核对写结果未知、接管、会话隔离及备份恢复。[正式包运行验收](m3-full-session-handoff-20261215.md) |
| M3 事项 15 | 4 次模型 503 按所配置连接回退。拒绝 401 回退及不合格候选，实际业务执行仍使用同一确认和任务标识。PostgreSQL 10 万事件和 24 路并发下验证有界检索与越权拒绝。[回退](m3-full-model-trace-parity-20261215.md) · [检索](m3-full-session-retrieval-20261215.md) |
| M3 事项 16 | 正式 CHAT 与签名测试 FLOW 按相同输入、模型桩和授权对照。工具顺序、分支、终态和产物一致，full 路由额外记录两条观测事件。full 专属能力在 lite 拒绝，full 三档报告验签、按文件脱敏及拒绝通过。off/auto/confirm、反向代理 HTTP/SSE 及候选失败回退均留有实机证据。[流程](m3-flow-profile-parity-20261215.md) · [同包升级](m3-full-cutover-rollback-20261215.md) · [跨包及外层入口](m3-full-cross-release-20261215.md) |
| M4 事项 17 | 本机正式 IAM、网关和 monitor 接收实际 M2 包。20 个 HTTP 场景核对签名、哈希、租户权限和重复导入。业务端点请求为 0。[导入](m4-diagnostic-import-20261215.md) |
| M4 事项 18 | 五类故障 Top1 正确，原生运行状态按现有作用域投影。正式 IAM 35 个 HTTP 断言，归因/监控/CLI 34 项和平台原生引擎 54 项全部通过。使用真实 Chrome、签名结论导出、客户归档和只读查询验证往返。业务端点请求为 0。[归因与结论](m4-diagnostic-attribution-conclusion-20261215.md) · [工作台](m4-diagnostic-workbench-browser-20261215.md) |

FLOW 使用签名测试包，本机发布库没有可核对的历史已发布 FLOW。Graph v1.0 支持范围和独立 LOOP 等尚未定稿的合同边界留在 11 号设计。PG 升级支持空专库候选及宿主停接、恢复和切换操作，未结案写入需要按原规则核对。已保留当前信任状态。E2 未访问或更改，平台整体验收使用现有 6f787bbc 对照在 M5 继续。
