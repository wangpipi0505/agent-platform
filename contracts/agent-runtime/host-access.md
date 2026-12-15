# 宿主入口与服务级保护

宿主完成最终用户认证和授权，再从认证结果生成稳定的 `userKey`，清除原有身份头，单次写入 `X-User-Key`。请求、SSE 握手及续接均执行这一处理。身份键区分大小写，接受 1–128 位可见 ASCII（逗号除外）。缺失、空白、重复和复合值均拒绝。单用户嵌入可配置 `fixedUserKey`，传入的身份头须与固定值一致。

部署在 `runtime.yaml` 的 `access` 段配置监听和入口。默认使用 `host-only`、`127.0.0.1:18190`。外部入口使用 `external`，包含由容器端口映射或代理暴露的 loopback 监听。对外入口或公开地址监听至少配置共享密钥与来源 IP 限制之一。共享密钥使用部署侧引用，宿主以 `X-Agent-Access-Key` 送入。两项同时配置时均须通过。

```yaml
access:
  exposure: host-only
  bindAddress: 127.0.0.1
  port: 18190
```

`allowedClientIps` 和 `trustedProxies` 使用实际 IPv4/IPv6 地址。部署一旦登记 `trustedProxies`，业务源端口只接收登记代理转发的连接。此时代理须覆写一条 `X-Forwarded-For`，并向运行时传入单个源地址。其他请求提供的转发头不会改变实际连接来源。宿主的代理路由和源端口访问限制随 A17 实测。HTTP 和 SSE 在辨识用户前应用同一套服务级保护。

[宿主配置 Schema](host-access.schema.json)


## 会话与 SSE 入口

在核对信任、已安装应用和本机默认模型后，启动 HTTP/SSE。

```sh
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar start --config runtime.yaml
```

目前提供 `/v1/apps/{code}/sessions` 的创建与本人列表、会话详情、轮次提交、增量事件和 SSE，以及 `/v1/runs/{id}` 的本人读取。会话列表使用 `mine=true`。SSE 使用排他的 `Last-Event-ID` 游标。会话、运行和事件均由已验证通道内的 `userKey` 限定，另一用户读取返回 404。

## 单步任务入口

冻结计划策略为 `off` 的纯对话应用支持 `POST /v1/apps/{code}/tasks`，提交 `mode: AGENT`、`requestId` 和 `goal`，可附 `inputs.message`。请求与同一宿主用户、应用及内容绑定。同参重提返回已有任务，异参重提返回 409。任务使用内部会话，独立于聊天会话列表。

宿主可读取本人任务列表，以及 `GET /v1/tasks/{id}`、`/result`、`/events` 和 `/events/stream`。任务事件沿用排他游标，跨用户读取返回 404。持有宿主入口不意味着可在客户端请求内授予工具权限。实际工具授权、计划和写确认分别按实施事项接入。

## 冻结工具授权及计划批准

宿主依据自己的认证结果和当前工具权限核对 Bundle 中的冻结守卫，清除客户端自带的 `X-User-Key` 和 `X-Agent-Tool-Grants`，再从受保护的服务通道写入授权。授权头使用不带填充的 Base64URL 编码 UTF-8 JSON，绑定本次 `releaseId`、`userKey`、`requestId`、原始 HTTP 路径 `path` 和 UTC `expiresAt`。 `tools` 中的工具码只从该精确发布的冻结定义及启用的部署绑定解析。授权缺失时可继续纯对话，工具清单为空。

对有业务意图能力的写工具，宿主在 `intents` 中按工具码传入 `id` 和 `expiresAt`。模型生成的参数不能替换授权里的业务意图。授权头有效期最长 15 分钟，写意图仍按设计约束最长 24 小时。部署按冻结 `endpointRef` 在 `tools.<工具码>` 中配置 `origin` 和必需的本地 `secretRef`。HTTP 方法、相对路径、鉴权类型和请求/响应 Schema 仍由签名包确定。部署可同时保存回滚版本的连接配置。

当冻结计划策略为 `confirm` 时，通过 `GET /v1/runs/{runId}/plan` 检查已固定的 `proposal` 和 `planDigest`，再向 `POST /v1/runs/{runId}/plan/confirm` 提交 `{planDigest,approve}`。宿主使用原运行的 `requestId` 及新的确认路径生成本次授权。计划批准只允许执行使用该摘要固定的内容，副作用还须有本地操作员的独立确认。 `auto` 策略由运行时验证并自动推进计划，`off` 直接执行。对于 `FLOW`，签名包声明的任务或会话触发方式、图定义及固定输入受同一计划与工具授权约束。

[本机验收回执](../../docs/evidence/standalone-agent-release/m2-local-host-20261215.md)
