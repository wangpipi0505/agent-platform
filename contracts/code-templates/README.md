# 固定代码模板和脚手架

[提示词模板](approved-code-prompt.json) 使用平台现有提示词模板接口发布精确版本。构建时可按应用发布冻结该提示词，用于生成供审阅的文本与测试样例。

[Python 模块模板](python-module-1.json) 指定审核后的模板代码、版本、摘要和结构化变量。`module_name` 用于输出文件中的模块路径，`project_title` 可选且默认使用模板标题。生成端核对模板清单及各文件摘要，并按允许的路径生成 `README.md` 和 `src/<module_name>/__init__.py`。生成结果由文件清单、文本、ZIP 字节、MIME 与精确 SHA-256 构成。

批准模板仅由部署方随服务制品提供。接口调用值只选择已审核版本和填写参数。清单带执行钩子、额外文件、路径越界、占位缺失、文件内容漂移或参数不符会失败。渲染只读已审核材料和生成字节。调用、读回执和受控产物应与已获批准的原请求保持同一主体和范围。

本目录保存台账 29 的模板规格。固定模板核对与平台签名票据、产物联调分别记录证据。事项 31 的编译、格式化和静态检查另行立项。

## 操作员生成和交付 ZIP

使用已授权的门户身份，将短期访问令牌存放在受本机权限保护的文件中。准备 UTF-8 变量文件，字段沿用 [Python 模块模板](python-module-1.json) 中的结构。

```json
{"module_name": "sample_service", "project_title": "文档工具"}
```

从项目根目录进入 `deploy/doc-toolkit`，填写实际门户来源和两个文件路径。

```sh
cd deploy/doc-toolkit
python -m doc_toolkit.publish_fixed_template --portal https://portal.example --token-file /path/to/portal-token --variables /path/to/variables.json
```

命令使用 Python 标准库、已审核的固定模板及其随附文件。ZIP 条目按固定顺序原样存储，文件元数据固定，便于跨系统比较产物摘要。命令通过 `POST /admin/artifacts` 上传 ZIP，再使用同一门户身份下载核对。成功时输出 JSON 回执，其中包含 `artifactId`、下载路径、`.zip` 文件名、MIME、字节数、产物 SHA-256、模板版本和模板摘要。

使用原变量文件并传入 `--artifact-id` 可只读复核本命令生成的产物。上传成功后若下载暂时失败，按返回的产物编号复核。平台按已验租户和主体决定下载权限。

版本化代码提示词使用原模板发布与渲染入口。固定模板和正式门户回执见 [台账 29 验收记录](../../docs/evidence/standalone-agent-release/b4-fixed-template-portal-20261215.md)。
