# M2 宿主 HTTP、SSE 本机回执

2026-12-15，Codex 按事项 09 验证本机宿主入口。平台对照提交沿用 `6f787bbc`，本次独立候选接续 `599c0c93`。宿主管理侧和独立运行服务都在本机，真实模型经预先授权的外部 `deepseek-flash` 连接。

本机用签名的纯对话用例包 `host-fixture` 启动，`releaseId` 为 `sha256:728e77a2cba570fc210e2e0fd9e66bf0a326960cf71195ab843d7f51d58b5545`，归档 SHA-256 为 `sha256:7d27cf8290e40e5dbb31b1b39d26cd1ea536ea47b94207b3693117d6d7206ab5`。用例包只含合成测试输入，无业务工具。

| 本机实测 | 结果 |
| --- | --- |
| 源端口与宿主代理 | 运行时用共享密钥、固定代理和客户端来源校验保护入口。直接请求运行时源端口返回 403，未认证请求宿主返回 403。 |
| 身份覆盖与作用域 | 宿主根据测试用户登录凭据写入 `X-User-Key`。传入不同用户头后，服务端仍创建到认证用户。两个用户的会话列表分别隔离，访问其他用户的会话、运行和 SSE 返回 404。 |
| 外部模型实际对话 | `POST /v1/apps/host-fixture/sessions/{id}/turns` 执行成功，查询运行时标记 `deepseek-flash` 及固定 `releaseId`。真实请求仅含合成文本，业务工具出站为零。 |
| SSE 与重连 | `Last-Event-ID=2` 获得按序的 `assistant/message` 和 `turn/end`，事件序号为 3、4。鉴权与会话归属在发送 SSE 正文前校验。 |
| 入站负例和本机测试 | 未保护外部暴露、非法身份头、代理直连、固定身份和跨用户读取用例通过。相同请求号重复提交保留原 run，模型只调用一次。Bundle 25 项、共用内核 7 项、独立运行时 10 项全通过。 |

本次覆盖本机宿主 P2-3、会话/运行及 SSE 的部分验收。A15 的任务和写入关联、A16、A13 的真实应用执行继续按 09–11 办理。M1 签名应用 `um-assistant@3` 的五项技能均冻结 `UM_ADMIN` 与 `region` 条件。现阶段运行时对缺少受权绑定的冻结技能保持拒绝启动，待宿主工具授权结果的接入方式定稿。E2 未参与本次验证。

[宿主入口配置](../../../contracts/agent-runtime/host-access.md)
## 单步任务本机实测

同一宿主保护链下使用另一份冻结计划策略为 `off` 的签名测试包 `host-fixture`，`releaseId` 为 `sha256:844e1a3ad9aacb385216b48ca340cd75d5c7bb4ba6591859c563668d2f2f8d6f`。候选服务、代理及 SQLite 均在本机，实际对话和单步任务均通过外部 `deepseek-flash` 推理。

- 会话和任务分别落入各自的作用域。宿主覆盖客户端自带身份，源端口直连被拒。拥有者可读取任务、结果和事件，其他用户读取均为 404。任务内部会话不会出现在聊天列表。
- 相同用户和 `requestId` 的同参重提返回同一任务，异参返回 409。用调用计数验证同参重提只派发一次。直接提交规划模式和客户端自授工具权限分别返回拒绝。
- 任务 SSE 从游标 2 补发 `STEP_FINISHED` 与 `TASK_FINISHED`。本机实测 7 组断言通过，包含原会话及 SSE 复跑。
- Java 21 运行 `mvn -o -B -ntp -pl agent-standalone -am verify`，Bundle 25 项、内核 7 项、独立运行时 21 项，共 53 项通过。另复跑平台 `BundleExportControllerTest`、`FrozenBundleSourceTest`、`ReleasePinsTest`，19 项通过。契约检查通过。

这一轮覆盖基础单步任务。M1 所用 `um-assistant@3` 的五项冻结工具授权、计划状态和确认相关用例按台账后续联调。
