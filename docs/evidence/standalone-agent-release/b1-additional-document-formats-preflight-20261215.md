# 台账 23 四项格式本机预验

2026-12-15，`feature/offline-agent-release-upgrade` 候选 `144b77cb` 加四个格式处理函数和金样用例。预验直接调用文档处理核心，正式 HTTP 端点、平台技能版本和发布回执在 22 完整收口后联调。 [HTTP 契约](../../../contracts/document-toolkit/openapi.json) · [既定限额](../../../contracts/document-toolkit/limits.json)

| 格式 | 实际通过的金样和拒绝场景 |
| --- | --- |
| XLSX 读取 | 指定工作表与单元格区域，核对数值、布尔值、公式与公式外观的纯文本。压缩响应预算后逐页拼回六个单元格，无遗漏。缺少范围和范围超限拒绝 |
| XLSX 生成 | 无模板生成和使用模板更新均可重新打开。数值类型、显式公式、以等号开始的纯文本、原模板样式和未更新单元格均保留。相同坐标重复和白名单以外的公式拒绝 |
| PDF 内嵌文本 | 指定页码并按请求顺序返回，内嵌文本页可读，纯图像页返回空文本。损坏、附件、加密及解码预算超限分别拒绝 |
| PPTX 读取 | 正文、组合内文字、表格顺序可核对。限制为一张时保留游标位置，随后能读到第二张。损坏演示文稿及形状数量超限拒绝 |

Windows amd64 Python 3.14.5 与本机隔离 WSL 中从官方 OCI 基础镜像复原的 Linux amd64 Python 3.12.16 各通过 8 项，0 失败、0 异常、0 跳过。Windows 同一变更复跑 DOCX 的 8 个回环 HTTP 用例全部通过。 [新增格式用例](../../../deploy/doc-toolkit/tests/test_additional_formats.py) · [DOCX HTTP 回归](../../../deploy/doc-toolkit/tests/test_http_service.py)

| 自拟文件 | 字节 | 实测 SHA-256 |
| --- | --- | --- |
| `inspection.xlsx` | 4,960 | `470037e24c24c248974a994953b7227cb8004eac5e9167635c263df307ff8e54` |
| `inspection.pdf` | 1,049 | `2dd677dcce8817e083554ffecf78b2e19b4b11f1313fc28d21debd25f2dea580` |
| `inspection.pptx` | 29,450 | `a74909daf9cb44952fb6c5ba2627d1e8b3ef0c285139e3dc41296f2d619b2c20` |

本机可复用金样目录为 `.local/document-toolkit/formats-golden-koqgp6gk/`。单测也会在专用临时目录按同样内容重新生成。

## 接线输入

- `office_formats.read_xlsx(path, params, offset, limits)`、`office_formats.extract_pdf(path, params, offset, limits)` 及 `office_formats.read_pptx(path, params, offset, limits)` 返回既有 OpenAPI 投影。 `offset` 由 HTTP 层校验已签游标并解出，翻页从完整输出单元之后继续。
- `office_formats.write_xlsx(template, params, destination, limits)` 只写本次私有暂存文件，接线时沿用写入审核、派发账、受控回执和原 run 归档。XLSX 出件领取和回执仍须绑定原调用及原主体。
- 四项处理使用阶段 21 的固定依赖与限额。工作簿仅接受有界格地址和允许的本地公式。PDF 在每次处理上下文内应用解码上限，组合形状与表格共用 OOXML 包结构校验。后续复用现有受限文档子进程。 [pypdf 配置](https://pypdf.readthedocs.io/en/stable/modules/configuration.html)

从仓库根目录的固定依赖环境复跑。

```text
python -m unittest discover -s deploy/doc-toolkit/tests -p test_additional_formats.py -v
python -m unittest discover -s deploy/doc-toolkit/tests -p test_http_service.py -v
```
