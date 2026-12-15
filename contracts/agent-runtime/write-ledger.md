# 独立运行时写操作记录

lite 将写操作记录放在部署目录的 `write-control.sqlite`。它和同目录的初始化标记由同一个部署管理。各发布版本的会话数据库保存在 `releases/`，会话删除与恢复不改变写操作记录。已初始化的部署缺少写操作记录时启动失败。

| 环节 | 持久化行为 |
| --- | --- |
| 请求本地确认 | 绑定租户、应用、发布、工具及版本、会话、运行、调用、用户、参数 SHA-256。配置默认有效期为 15 分钟，且受业务意图原始有效期限制。 |
| 确认与派发 | 由受权审核入口提交审核人及已核对的参数摘要。运行时独占领取，先提交状态与幂等键，再将派发权交给调用适配器。计划批准由单独的执行契约处理。 |
| 中断 | 派发后无确定结果时记为 `UNKNOWN`。lite 进程在独占运行锁内恢复中断记录。结果未知期间，同一意图不能再次派发。对于没有意图能力的工具，暂停该工具的后续写入。 |
| 核对与重派 | 需要可信回执或人工核对结果及其证据摘要。确认已生效时复用既有处置结果。确认已终止且未生效后，有效意图可为新调用申请新的确认。初次接收的有效期上限默认 24 小时，过期仍保留结果未知记录。 |

## 部署方配置和本机入口

部署在 `runtime.yaml` 中登记可审核用户和各自密钥引用。密钥使用部署方保管、至少 32 字节的独立随机值。

```yaml
writeConfirmation:
  reviewers:
    operator: file:./private/write-reviewer.key
  spool: ./local-write-review
```

运行时进程也可用 `start --confirmation-spool <dir>` 指定确认单目录。部署方以本机文件权限管理配置、键文件及确认单目录。会话或工具请求只能申请确认，确认决定由审核人签收。

| 本机操作 | 行为 |
| --- | --- |
| `write-status --config runtime.yaml` | 查看派发中及结果未知计数。 |
| `write-pending --config runtime.yaml` | 查看待确认和待核对的绑定摘要。 |
| `write-confirm --config runtime.yaml --id <approvalId>` | 在 TTY 输入审核人和密钥、核对绑定后显式选择 `APPROVE` 或 `DENY`。密钥输入不回显。 |
| `write-reconcile --config runtime.yaml --id <approvalId> --evidence-sha256 <sha256>` | 在 TTY 核对下游终态和证据，选择 `APPLIED` 或 `NOT_APPLIED`。确认未生效前须核实原操作已终止且确未写入。 |
| `write-submit --config runtime.yaml --receipt <receipt.json>` | 无 TTY 时导入本机审核人签署的确认或核对回执。 |

## 无 TTY 确认单

运行时在 `pending/<approvalId>.json` 原子发布确认单。单据含部署租户、应用、发布、工具与版本、用户、会话、运行、调用、参数哈希、意图及有效期。受权审核人核对后签署回执并原子放入 `approved/<approvalId>.json`，运行时轮询取回对应单据。确认单仅保存参数摘要。审核人在本机业务系统核对实际动作内容。

回执包含 `kind`、`approvalId`、`actionSha256`、`reviewer`、`decidedAt`、`decision`、`mac`。`approvalId` 和 `actionSha256` 沿用待确认单，`decidedAt` 是 UTC ISO 8601 时间。普通确认的 `kind` 为 `confirmation`，`decision` 为 `APPROVE` 或 `DENY`。结果核对的 `kind` 为 `reconciliation`，`decision` 为 `APPLIED` 或 `NOT_APPLIED`，并附 `evidenceSha256`。结果核对通过 `write-submit` 显式导入。

`mac` 为审核者密钥对以下字段按行计算的 HMAC-SHA256，使用 UTF-8、LF 分隔且保留最后一个 LF，输出 64 位小写十六进制。普通确认最后一行为空。

```text
agent-platform.write-confirmation.v1
<kind>
<approvalId>
<actionSha256>
<reviewer>
<decidedAt>
<decision>
<evidenceSha256 或空行>
```

确认期间可以读取状态。通过确认后，运行时在维护互斥区内重核宿主工具授权并登记独占派发，再于离开互斥区后、进入工具适配器前重新核验授权。第二次核验拒绝时登记未送达。进入适配器后发生超时、断开、异常或结果合同校验失败时保守记为 `UNKNOWN`。同一业务意图确认已生效后，重提返回已落账的处置状态和结果摘要。下游幂等键按该工具契约转发。
