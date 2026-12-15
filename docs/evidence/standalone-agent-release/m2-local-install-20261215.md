# M2 本机安装与激活回执

2026-12-15，Codex 在本机 WSL 的独立网络命名空间验证台账 07。环境只有回环接口，没有 IPv4/IPv6 路由。输入为 [M1 技术签收](m1-local-iam-20261215.md)实际下载的同一归档。`releaseId` 为 `sha256:8c8f0e13c0c54529991260b6a4deeb29ff248fbcbd55b387ebef707de5e79e14`，归档 SHA-256 为 `sha256:2000a19909803253debb2f3a3cf63edb126f91e46cc18e23f1f722a01ef121b5`。套件运行期间，模型及业务工具出站均为零。

| 核验 | 实际结果 |
| --- | --- |
| 输入和信任 | 独立预置根导入信任版本 1，安装时核对交接的两个标识。错误归档 SHA-256、错误 `releaseId`、损坏归档、不支持的 full 档位均被拒绝。失败时没有切换激活指针。 |
| 首次安装 | 实际签名包验证、复制暂存、SQLite 初始化与复验成功。SQLite 实测为 WAL，`quick_check` 返回 `ok`，挂载元数据中的租户、应用和发布标识与交接回执一致。 |
| 本机回读与重试 | `check` 和重试同一安装输出同一回执。断网核验返回 `ACTIVE`。本地独立签名夹具验证了第二应用拒绝与遗留已验证暂存的中断恢复。 |
| 吊销 | 在独立测试信任状态导入版本 3 后，`check` 以 `RELEASE_KEY_REVOKED` 拒绝同一安装。使用正常交接信任版本 1 复查，仍读取同一激活记录。 |
| 构建 | Java 21，`mvn -o -B -ntp -pl agent-standalone -am package`。Bundle 25 项、执行内核 7 项、SQLite 安装 3 项均通过。 |

此回执覆盖 A4b 的本机安装和启动前校验。运行服务、宿主 API/SSE、实际对话与写入恢复仍分别在 08–13 完成。配置见 [lite 安装配置](../../../contracts/agent-runtime/installation.md)。
