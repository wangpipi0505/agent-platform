# 台账 21 文档工具契约与本机核验

2026-12-15，`feature/offline-agent-release-upgrade`，候选基线 `9bfc8ff0` 加本文列出的 21 交付物。验收范围为 HTTP 与文件契约、依赖及许可、资源限制、存量目录扫描、DOCX 金样。 [契约](../../../contracts/document-toolkit/README.md) · [OpenAPI](../../../contracts/document-toolkit/openapi.json) · [限额](../../../contracts/document-toolkit/limits.json) · [部署验证入口](../../../deploy/doc-toolkit/README.md)

## 候选及运行结果

| 项目 | 环境与输入 | 实际结果 |
| --- | --- | --- |
| 工作机锁定安装 | 本机 Windows amd64，CPython 3.14.5，新建专用 venv。PyPI 二进制 wheel，`--only-binary=:all: --require-hashes` | 十个确切版本安装成功，`pip check` 无依赖缺口 |
| 目标部署锁定安装 | 本机隔离 WSL，官方 Debian slim-trixie Linux amd64 镜像根目录，CPython 3.12.16。已校验 OCI 清单和四个层的摘要，在临时根目录从 wheelhouse 使用 `--no-index --require-hashes` 安装 | 十个目标 wheel 安装成功，`pip check` 无依赖缺口 |
| DOCX 金样及契约 | Windows 测试环境及上述 Linux 根目录，Linux 测试进程 UID／GID 均为 65532 | 各 9 项通过，0 失败，0 异常，0 跳过。覆盖有序标题／段落／表格、新建 A4 文件、实际临时文件拷贝后大小及摘要、跨 run 模板替换及样式保留、模板变量异常与无效 ZIP。包含注册契约字段反查和 XLSX/PDF/PPTX 库加载冒烟 |
| OpenAPI | Windows 临时校验目录，`openapi-spec-validator 0.9.0` | `openapi.json: OK`。六个处理端点、取件、只读回执和探活均纳入 |
| Compose | 本机 Docker 客户端，显式本机 named pipe | `compose config --quiet` 退出 0。Docker daemon 未运行，整机的实际容器启动待后续联调。Linux 证据来自按摘要复原的基础根目录 |
| 存量技能 | 本机专用 PostgreSQL `agent_platform_v12`，`BEGIN READ ONLY`，从 `skill.skill` 和当前 `skill.skill_version` 只读取代码、登记状态和类型 | 目录 3,753 条，2,872 条处于 `PUBLISHED`。按代码及名称检索 DOCX／Word／Office／XLSX／Excel／PDF／PPTX／文档／表格／幻灯片无命中。仓库中的登记脚本和技能服务定义也未找到 13 号六项代码 |
| 许可 | 官方 PyPI 发布元数据、锁定的 Linux wheel 与源码包 | 10 项已登记。八个 wheel 保存自带许可文本，openpyxl 和 et-xmlfile 的许可原文从验过摘要的源码包随容器保存。 [许可清单](../../licenses/doc-toolkit.md) |

官方 OCI 镜像索引摘要为 `sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016`，验证 Linux amd64 平台清单摘要为 `sha256:4a68d3169325c47e1bafbb86425220f03fbdff6f079a419e8d39407183288217`。Dockerfile 固定后者。 [Python 官方镜像](https://hub.docker.com/_/python) · [wheel 锁](../../../deploy/doc-toolkit/requirements.lock)

| DOCX 输入 | 字节 | SHA-256 |
| --- | --- | --- |
| `source.docx` | 35,617 | `d44d6d41abdc2f2eeae2a5ee5dc98d2fa16b8021dc299184e3e5484eac7c7e71` |
| `template.docx` | 35,473 | `182b80df246064eb4aa5afc6c58cc145b89a815709545e7a64908bf6e78e74b9` |

## 复跑命令

在候选仓库根目录执行。激活固定依赖环境后运行测试，契约校验器安装在独立临时目录。

```text
python -m pip --isolated install --only-binary=:all: --require-hashes -r deploy/doc-toolkit/requirements.lock
python -m pip check
python -m unittest discover -s deploy/doc-toolkit/tests -v
python -m openapi_spec_validator contracts/document-toolkit/openapi.json
docker --host npipe:////./pipe/docker_engine compose -f deploy/doc-toolkit/compose.yaml config --quiet
```

存量筛查采用 `skill.skill` 到同租户 `skill.skill_version` 的当前版本连接。代码按 `doc/docx/word/office/document/xlsx/excel/pdf/ppt/pptx/spreadsheet/slide` 关键词筛查，同时筛查中英文格式名称，查询只返回登记元数据与总数。候选使用本机回环连接。六项能力均按新技能版本登记计划执行。

## 进入 22 的接线项

22 接手实现并核验正式票据、可选模板映射、正常归档和结果未知后的只读取件。现有管理端扩展名回退到 `.bin`，需在真实下载回归确认 DOCX 映射。验证时使用本机平台 IAM、私有产物存储和两个主体，记录实际票据拒绝、生成超时、同键最多一次写 POST、回执查询与原 run 下载的字节事实。服务环境登记随实际候选一起回写 10 号清单。 [22 完成条件](../../../contracts/document-toolkit/README.md#22-的实施前置与验收)
