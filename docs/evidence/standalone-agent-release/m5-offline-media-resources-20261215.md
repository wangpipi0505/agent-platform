# M5 本机离线介质与资源核验

2026-12-15，使用本机 WSL 的 Linux x86_64 musl 环境、OpenJDK 21.0.13.1 和 PostgreSQL 16.16。介质由 `d51dcd11` 的运行时和验包 CLI 构建，内含正式 `um-assistant@3` 签名交付物，沿用 M1 的冻结归档和信任。验收全程使用本机服务、私有回环网络及确定性模型和工具桩。实际外部 `deepseek-flash` 的同包证据见 [M3 正式包实测](m3-full-session-handoff-20261215.md)。E2 保持冻结。

- 介质 `.local/m5/um-assistant-offline-linux-x86_64-musl.tar.gz` 共 67,953,574 字节，SHA-256 为 `bb26b63f4cb7c646bd99ce6d4b16950ec15a1fe394e1e30b4b94e1df3230eea1`。
- 正式发布 `releaseId` 为 `sha256:8c8f0e13c0c54529991260b6a4deeb29ff248fbcbd55b387ebef707de5e79e14`，归档 SHA-256 为 `2000a19909803253debb2f3a3cf63edb126f91e46cc18e23f1f722a01ef121b5`。

## 台账 19 实测

| 用例 | 结果 |
| --- | --- |
| 版本入口 | 正式 IAM 使用本机 Chrome 从同一已发布版本导出 lite 和 full，8 件实际下载与响应字节相同，两份归档断网验签。越权、草稿和关闭开关均按预期处理。[版本页回执](m5-version-bundle-browser-20261215.md) |
| 自带运行库和校验 | 新目录解包，74 件材料的校验和全部通过。用介质自带 Java、包装命令和独立预置根开启当前信任。两个 full 进程和一个 lite 进程用原签名包分别完成安装或准备及 HTTP 执行。 |
| 断网执行及诊断 | 私有网络仅有回环接口且无 IPv4/IPv6 路由。同包复跑会话、任务、外部宿主授权边界、主模型 503 后回退、SSE 重连和三档诊断。每档两项只读工具各调用一次，无业务写。三个诊断 ZIP 验签及逐文件脱敏通过，导出新增业务和模型请求为 0。 |
| 信任轮换 | 用介质自带验签器和另行签发的本机测试根，验签由当前签发键过渡到 `VERIFY_ONLY`，旧测试签名仍可验。吊销及回放清单分别返回 `RELEASE_KEY_REVOKED`、`TRUST_ROLLBACK`。首次复跑中的不相配测试根返回 `TRUST_SIGNATURE_INVALID`。 |
| 升级与回退 | 用介质内 CLI 和两个签名测试发布复跑 lite。等待超时进入只读，旧会话仍可读。模型自检失败时保留旧发布并恢复受理。成功升级保留原运行绑定。按现行信任 v2 回退可以读回原会话。full 正式包的同包升级与不同发布的隔离候选退回沿用[同包回执](m3-full-cutover-rollback-20261215.md)及[跨发布回执](m3-full-cross-release-20261215.md)，介质含切换检查与运维步骤。 |

介质的构建入口为 [package-offline.py](../../../deploy/standalone/package-offline.py)，本机原始回执 `.local/m5/offline-media-validation-final.log` SHA-256 为 `9aeef757c30e518390d9a236dfba30a79a8bb675f8c2cf3f3ea16468e9f48bef`。

## A12 资源测量

同一介质和正式包，在本机 cgroup v2 设置 `cpu.max=200000 100000`、`memory.max=2147483648`、禁交换，进程亲和性保持 CPU 0 和 1。冷启动从创建新进程到首次受权 HTTP 200，包含本地启动探针。每轮使用相同已安装配置。闲置 10 秒后读取目标进程 `VmRSS`。Linux 全局页缓存保持现状。

| 轮次 | 冷启动秒 | 闲置 MiB |
| --- | --- | --- |
| 1 | 0.837 | 93.57 |
| 2 | 2.467 | 92.20 |
| 3 | 2.313 | 92.80 |
| 中位数 | 2.313 | 92.80 |

原始测量 `.local/m5/a12-measurement.log` SHA-256 为 `be5a445a23bda6cf2a0bece869fa03c491b8849587abf74c7245b0cef098c38e`。实测低于 11 号的建议阈值，A12 是否纳入正式签收保留评审确认。三次测量后本机测试服务和专用资源组已清理。
