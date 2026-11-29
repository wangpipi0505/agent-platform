# 2026-11-30 E2 全量测试记录

**A 批顺序中断，阻断缺陷为 P1 R-52。** 真实 USER 的 CHAT 轮次在模型调用失败后持续占用会话。B、C 批的入口均要求 A 通过，本轮执行数为零。R-22 正式发布门禁待核对，S-5 签认待办。[逐例执行表](case-matrix.md)

| 范围 | 本轮结果 |
| --- | --- |
| 全部八场景 | 7/8，原断言 189/191；191 项标识和顺序与 11 月 27 日相同 |
| 抽验 S1、S3、S8 | 22/22、31/31、28/28，合计 81/81 |
| 追加授权断言 | 10/10，标识与基线一致 |
| 前端 | 全套首次 632/638，独占复验 638/638；类型检查及生产构建成功 |
| 09 §3 逐例 | 九域加模型、评测共 63 例。13 通过、2 失败、19 部分、29 未执行 |
| 六类错误码 | 集成路径拒绝取得对外回执，审计配对未执行；其余五项未执行 |

本轮为 E2 单环境测试。11 月 27 日的 R-51 是同候选的历史通过证据，本轮 189/191 独立记录。[八场景原始回执](m5-3-e2e-report.json) · [逐项差异](assertion-diff.json) · [11 月 27 日基线](../2026-11-27-R-51/m5-3-e2e-report.json)

## R-52 的最短复核路径

1. 在隔离 IAM 环境，以已授予应用范围的 USER 向 `/v1/apps/r22e2-real-v2/sessions` 创建本人会话，再向其 `/turns` 提交中文及 emoji 的普通文本。两次均为 200。会话为 `s_de4fbc17357444b19f82193f7eb0e5da`，运行号为 `r_3645b36da8b34f2ab709755957a8e123`。[请求与流帧](ft-session.txt)
2. 用同一运行号关联 `model.call_log.run_id` 与 `engine.run.public_id`。北京时间 00:19:37，模型网关将唯一一次调用记为 FAILED / SYS-MODEL-503。00:19:42，运行授权记录为 AUTHORITY_DENIED，记录时间早于授权截至的 00:20:16。模型供应商原始 HTTP 状态及权威服务拒绝的底层原因尚未确定。[模型与运行事件](turn-history.txt) · [授权时间顺序](authority-facts.txt)
3. 本人读取快照和 SSE，水位一直为 2，仅有 `turn/start` 与 `user/message`。节点租约过期 202 秒后运行、节点和尝试皆为 RUNNING，`turn/end` 为 0。该用户在同一会话提交一个新请求，得到 409 `CHAT_TURN_ACTIVE`，traceId 为 `f6e361b4-70c0-4893-b8bb-f0c79f26bfbe`。00:25:08 最后一次读库，距离受理约 351 秒，状态依旧。用户可复读已生成的两帧，助手回复和轮次结束帧缺失。[本人续聊回执](turn-followup.txt) · [最终读库](authority-facts.txt)
4. 开发复验按同一授权的门户 CHAT，在隔离环境复现模型失败，核对调用仅发送一次、客户端读到可解释的结束状态、本人下一轮可用。R-48 的历史样本走宿主 AGENT 任务，本缺陷单独归 R-52。[模型流水、运行授权与主栈对照](run-evidence.txt)

此样本由现有 DeepSeek 路径自然触发，重复普通提问未必产生同一上游故障。前述时间为观察事实。模型网关失败与引擎未收口分别取证。

## 首轮失败和断言订正

| 类别 | 用例与复验 | 处置 |
| --- | --- | --- |
| 产品缺陷 P1 | FT-SES-02，用户同一会话无法继续，见 R-52 | 按 §7.12.6 顺序中断 |
| 暂态故障，归因待核 | S2 确认重放一次 503 IAM_AUTHORITY_UNAVAILABLE，连带序号断言失败。三个独立计划各自首次确认及同号同参重放均 200，每次 confirmSeq=1。authority/gateway/engine 未重启，未取得与该请求对应的底层故障原因 | 保留首轮红项，下轮重跑全部 191 项。[独立重放](plan-replay.txt) · [依赖诊断](iam-diag.txt) |
| 本地复验 | 首跑 Vitest 与构建并行，5 例超过 5 秒，1 例期望 200 实得 409。构建结束后保留默认超时，以单 worker 全套重跑 638/638。并发资源竞争属于可能原因 | 两次结果均归档。[首次](vitest.txt) · [复验](vitest-recheck.txt) · [构建](web-build.txt) |
| 断言过时 | 冻结基线报告由真实 IAM 入口生成；旧入口会启动模型桩。按 04 §5.1 订正会话生产路径，按错误码契约区分 HTTP、审计事件和任务终态；SEC-02 区分门户归属拒绝与资源隐藏 | 修正台账及细则并留存文本差异。[判据 diff](criteria.diff) |

## 环境与清理

冻结源码 `489b5a177b6429024378113820ef5b8f97ab5d77`，主栈八个业务容器均为 `cand-20261127-489b5a17` 且 healthy。18180–18185 全部 UP，门户 18091、ums 19070 和现有模型代理均可达，Prometheus 7/7 up。app/engine/skill/model/monitor 非种子迁移链尾为 128/238/322/306/506。sgv 文件与目录已核实，8080 空闲。旧 E1 栈独立运行。主栈门户模型探针得到预期的 32 个字符，调用流水与运行 usage 同为 63/61/124，探针票撤销 200。[环境原始输出](preflight.txt) · [主栈模型探针](model-probe.json) · [同号计量](run-evidence.txt)

场景库 `s4_e2e` 与 Redis 处于独立网络命名空间。ADMIN、USER 由真实权威服务分别签发门户会话。用例结束后两张票撤销均为 200，临时目录密钥已撤销，隔离容器、库和临时凭据文件均清理。主库核查 R-51 场景前缀的任务和集成凭据均为 0；主栈八容器健康，门禁配置与原备份一致。[场景和受保护取消落库](scenes.txt) · [清理](cleanup.txt)

## 复核命令

E2 自检脚本和本轮定向探针使用原始命令归档。重新执行时使用新的私有目录与该次实际返回的会话号、运行号。现场实际启动、关闭及票据清理均有独立回执。[自检命令](commands/preflight.sh) · [会话请求](commands/ft-session.sh) · [确认重放](commands/plan-replay.sh)

```sh
# E2。按冻结源码 scripts/e2e/README.md 的“E2 真实 IAM 与隔离库”准备命名空间
python3 "$suite/provision-iam.py" start "$candidate" "$scenario_dir"
docker run --rm --network "container:$prefix-pg" \
  -e E2E_GATEWAY=http://127.0.0.1:18090 -e E2E_ENGINE=http://127.0.0.1:18090 \
  -v "$suite:/suite:ro" -v "$scenario_dir:/result" -w /result \
  node:22-bookworm-slim node /suite/run-iam.mjs
# 拉取 m5-3-e2e-report.json 后，核对回执并清理本轮专用命名空间
python3 "$suite/provision-iam.py" cleanup "$candidate" "$scenario_dir"
```

```sh
# 证据目录内比较标识、顺序、数量及结果
python compare.py
# 源码 web/ 下的首次测试、生产构建和独占全套复验
npm test -- --maxWorkers=3
npm run build
npm test -- --maxWorkers=1
```

恢复顺序为 R-52 的同入口回归、冻结修复候选、重跑 A 批、A 通过后执行 B 和 C。R-22 正式门禁仍待发布负责人独立签认。
