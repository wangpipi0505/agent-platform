# platform-docs 能力包交付说明

台账 24 使用 EX-10 已冻结的 `platform/v1` 声明。正式 JSON 由同一环境的六份精确技能发布元数据生成。下表钉住文档服务的操作，技能版本、版本 ID 和契约摘要由实际注册回执提供。

| 技能编码 | 文档服务操作 | 用途 |
| --- | --- | --- |
| `doc_docx_read` | `POST /v1/docx/read` | 只读 |
| `doc_docx_write` | `POST /v1/docx/write` | 确认后生成 |
| `doc_xlsx_read` | `POST /v1/xlsx/read` | 只读 |
| `doc_xlsx_write` | `POST /v1/xlsx/write` | 确认后生成 |
| `doc_pdf_extract` | `POST /v1/pdf/extract` | 只读 |
| `doc_pptx_read` | `POST /v1/pptx/read` | 只读 |

## 生成与导入

将普通发布入口或正式注册查询返回的六份精确版本元数据放入同一个 JSON 数组。数组元素可以是成功响应的 `data`，也可以保留 `code=OK` 外壳。每项包含精确版本、版本 ID、状态、发布契约和摘要。生成器使用平台的规范化规则重新计算摘要，核对已发布状态，以及共同守卫、文档服务来源、批准连接修订和读写协议。普通发布响应中的 `authConfigured=false` 还原为空鉴权引用后参与摘要校验。输入包含缺失、重复、草稿、摘要不符或不同连接时，命令失败且无声明输出。后续绑定解析通过服务间正式授权回读每项注册状态。

```sh
mvn -pl app-management -am -DskipTests package
java -Dloader.main=cn.agentplatform.app.domain.PlatformDocsDeclaration \
  -cp app-management/target/app-management-0.1.0-SNAPSHOT.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  published-skill-metadata.json test http://127.0.0.1:18087 1.0.0 '<实际文档服务构建标识>' \
  > platform-docs.json
```

示例地址只用于本机验证。正式交付时使用六份发布元数据中的同一已批准来源与实际构建标识。声明列出需要执行的验证门禁，评测和发布结果由候选回执出具。

1. 用原 `POST /admin/capability-packages/import` 提交生成的声明。
2. 用原 `POST /admin/capability-packages/{id}/bindings/resolve` 解析 `environment` 与 `routeProfileId=doc-toolkit`。`bindings` 可传空数组，由声明提供全部精确版本和摘要。
3. 解析服务核对六项发布技能的相同连接档案及环境绑定修订，并从 App 本租户的批准配置查验服务来源、操作白名单及每项技能的用途授予。六项全部通过后才写入同一解析回执。
4. 通过原 `POST /admin/capability-packages/{id}/applications` 创建草稿，保留能力包来源，继续执行原 App 的候选评测、预检和发布。

六项各引用自己的 `HTTP_SYNC` 接口。有固定六项工具的 `doc-toolkit` 路线以 DOCX 读取接口作路线入口，解析按每项工具实际引用的接口核验。其它能力包沿用原路线的同一执行入口约束。普通文档生成沿用原确认、同服务只读回执及产物下载规则。[文档服务契约](../document-toolkit/README.md)
