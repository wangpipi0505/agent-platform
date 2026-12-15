# doc-toolkit 第三方许可清单

发布基线为 Linux amd64 的 Docker Official Image `python:3.12.16-slim-trixie`，OCI 平台清单摘要为 `sha256:4a68d3169325c47e1bafbb86425220f03fbdff6f079a419e8d39407183288217`。基础镜像保留 Python 许可和 Debian `/usr/share/doc` 中的发行版许可证。 [Docker Official Image](https://hub.docker.com/_/python)

| 包版本 | 用途 | 许可证及来源 |
| --- | --- | --- |
| python-docx 1.2.0 | DOCX | MIT · [PyPI 发布](https://pypi.org/project/python-docx/1.2.0/) |
| openpyxl 3.1.5 | XLSX | MIT · [PyPI 发布](https://pypi.org/project/openpyxl/3.1.5/) · [源码许可](doc-toolkit/openpyxl-3.1.5-MIT.txt) |
| pypdf 7.4.0 | PDF 内嵌文本 | BSD-3-Clause · [PyPI 发布](https://pypi.org/project/pypdf/7.4.0/) |
| python-pptx 1.0.2 | PPTX | MIT · [PyPI 发布](https://pypi.org/project/python-pptx/1.0.2/) |
| defusedxml 0.7.1 | 防御性 XML 解析 | PSFL · [PyPI 发布](https://pypi.org/project/defusedxml/0.7.1/) |
| et-xmlfile 2.0.0 | openpyxl 依赖 | MIT，含 Python 派生代码许可 · [PyPI 发布](https://pypi.org/project/et-xmlfile/2.0.0/) · [MIT 原文](doc-toolkit/et-xmlfile-2.0.0-MIT.txt) · [Python 派生代码原文](doc-toolkit/et-xmlfile-2.0.0-Python.txt) |
| lxml 6.2.1 | DOCX／PPTX 依赖 | BSD-3-Clause，附带组件许可位于 wheel 的 `LICENSES.txt` · [PyPI 发布](https://pypi.org/project/lxml/6.2.1/) · [lxml 许可](https://lxml.de/license.html) |
| Pillow 13.0.0 | python-pptx 依赖 | MIT-CMU，附带组件许可位于 wheel 的 `LICENSE` · [PyPI 发布](https://pypi.org/project/Pillow/13.0.0/) |
| typing-extensions 4.16.0 | DOCX／PPTX 依赖 | PSF-2.0 · [PyPI 发布](https://pypi.org/project/typing-extensions/4.16.0/) |
| XlsxWriter 3.3.6 | python-pptx 依赖 | BSD-2-Clause · [PyPI 发布](https://pypi.org/project/XlsxWriter/3.3.6/) |
| Waitress 3.0.2 | 内网 WSGI 服务 | ZPL-2.1 · [PyPI 发布](https://pypi.org/project/waitress/3.0.2/) |
| python-multipart 0.0.34 | 有界 multipart 解析 | Apache-2.0 · [PyPI 发布](https://pypi.org/project/python-multipart/0.0.34/) |
| PyJWT 2.15.1 | IAM 票据解析和校验 | MIT · [PyPI 发布](https://pypi.org/project/PyJWT/2.15.1/) |
| cryptography 51.0.1 | RS256 验签，包含随附组件许可 | Apache-2.0 或 BSD-3-Clause · [PyPI 发布](https://pypi.org/project/cryptography/51.0.1/) |
| cffi 2.1.1 | cryptography 传递依赖 | MIT-0，wheel 保留随附组件许可 · [PyPI 发布](https://pypi.org/project/cffi/2.1.1/) |
| pycparser 3.12 | cffi 传递依赖 | BSD-3-Clause · [PyPI 发布](https://pypi.org/project/pycparser/3.12/) |

[wheel 锁](../../deploy/doc-toolkit/requirements.lock) 同时固定目标部署和本机验证的包字节。十四个 wheel 带许可证文本，发布时保留安装目录中的 `*.dist-info` 及其许可文件。openpyxl 与 et-xmlfile 的 wheel 缺许可原文，已从对应 PyPI 源码发布包提取原文，镜像跟随本文一起纳入。后续每次升版重做依赖完整性、许可证和格式金样核对。
