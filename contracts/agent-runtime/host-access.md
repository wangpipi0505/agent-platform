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

启动用例以签名的纯对话包完成了本机真实推理和 SSE 往返。含冻结工具的发布仍需宿主工具授权及端点绑定，缺失时给出明确的启动拒绝。任务、计划和写入确认按后续事项接入。

[本机验收回执](../../docs/evidence/standalone-agent-release/m2-local-host-20261215.md)
