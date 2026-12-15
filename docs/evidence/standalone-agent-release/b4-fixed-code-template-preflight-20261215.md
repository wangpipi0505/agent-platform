# B4 事项 29 固定代码模板预验

2026-12-15，本机 Windows 定向运行 `python -m unittest discover -s tests -p 'test_fixed_templates.py' -v`，5 项通过，0 失败、异常及跳过。使用项目自建的静态 Python 模块模板，版本 1，清单 SHA-256 `908362eaaa0b1df12636829bac7340d3bbf543f6f7edcd8307b47d611a4d4c23`。

- 同一参数的文本和 ZIP 可重复，逐字节核对摘要。默认标题、中文标题及合法模块名通过。下载候选产物的文件清单及 Python 源码语法由测试直接读取验证。
- 缺少必填参数、额外参数、Python 保留字、变量中的路径、非法标题、错误模板摘要均拒绝。
- 即使测试夹具使用与其清单一致的摘要，绝对路径、父目录、隐藏工作流路径、未登记执行钩子和不匹配的模板文件均被拒。

已提供可由平台原有提示词模板入口发布的代码文本规格及固定模板生成核心。平台已发布提示词、同主体取件、受控产物归档和真实下载尚待联合验证。此轮没有执行生成代码，E2 保持冻结。[模板合同](../../../contracts/code-templates/README.md)

## 正式提示词模板发布

同日以隔离候选的实际 IAM 管理账号在正常模板目录建立 `approved-code-text` 并发布版本 1。随后通过 `/admin/prompt-templates/{code}/versions` 读回 PUBLISHED。冻结摘要 `df7b021349102587726567af7c34f7b936eba0a521dec9ad7e312f7ef7f7f821`，真实本机回执 `.local/b1/code-prompt-publish.log`。该场景完成版本化提示词的发布门槛，平台渲染和受控模板文件下载继续按事项 29 执行。
