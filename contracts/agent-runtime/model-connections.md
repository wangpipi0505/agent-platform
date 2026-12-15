# 本机模型连接

独立版每个部署维护自己的模型列表。`models.defaultConnectionId` 选择本应用唯一实际使用的 lite 连接。签名 Bundle 的模型用途、能力和两个摘要沿用交接回执。平台侧模型列表与绑定继续由平台管理。

把待应用的连接保存为单独的 YAML 文件。凭据填写引用，部署目录可以保存环境变量引用或已挂载文件引用。

```yaml
defaultConnectionId: my-model
connections:
  - id: my-model
    displayName: My Model
    protocol: OPENAI_COMPATIBLE
    endpoint: https://model.example/v1
    modelName: my-chat-model
    secretRef: env:AGENT_SECRET_OFFLINE_MODEL
    enabled: true
    capabilities: [chat, tools]
    contextWindow: 32000
```

```sh
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar models --config runtime.yaml
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar model-apply --config runtime.yaml --settings models-proposed.yaml
java -jar agent-standalone-0.1.0-SNAPSHOT-cli.jar model-check --config runtime.yaml
```

`model-apply` 先核对默认连接是否满足已安装 Bundle 的能力和上下文下限，再对启用项做连测。`tools` 的探测只要求模型返回声明好的测试函数。运行时不会派发这条工具调用。任一连接或凭据失败，原有配置保持有效。通过后原子写入 `runtime.yaml`，已经启动的服务按重启流程读取新配置。

`models` 输出通过连测且符合当前 Bundle 的连接标识、显示名和默认标记。宿主管理端可通过本机受权入口消费这份结果生成下拉。初始无模型时返回空列表。暴露给业务端的 HTTP/SSE 只处理宿主运行请求。`model-check` 用已保存的默认连接复验访问和能力。

本机实测见 [模型连接回执](../../docs/evidence/standalone-agent-release/m2-local-model-20261215.md)。
