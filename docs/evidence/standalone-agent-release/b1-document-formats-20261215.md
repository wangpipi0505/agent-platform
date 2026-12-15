# 六项文档能力本机验收

## 文档服务

在同一优化分支用 Windows Python 3.14 及锁定的 Linux amd64 Python 3.12.16 各执行 39 项，共 78 项通过，零失败和跳过。Linux 用 UID/GID 65532 在仅启用 loopback 的私有网络命名空间执行，IPv4 与 IPv6 均无默认路由，锁定依赖校验通过。

| 检查 | 回执 |
| --- | --- |
| 三类新增读取 | 已签名 XLSX 读返回六个保真单元格类型，PDF 文字页和图像页分别返回正文与空正文，PPTX 按幻灯片翻页。三类草稿使用对应操作预检通过。 |
| 新建及模板 XLSX | 两种模式分别生成同一请求可重复查询的一份文件。取件精确 MIME、`.xlsx`、长度、SHA-256 均与回执及下载字节一致。模板格式保留。 |
| 入口和主体边界 | 非对应技能和旧格式的请求 ID 拒绝 403。预检票用于正式写入、DOCX 与非 DOCX 预检串用均拒绝 403。非对应租户取件 404，同文件游标跨主体拒绝。 |
| 输入和资源边界 | 错误 MIME 返回 415，损坏样本返回 400，PDF 页数超限返回 413，处理时限到达返回 504。试渲染后持久化写回执行数仍为 0。 |
| 回归 | DOCX 原读写与回执、格式金样、模板发布 CLI、契约检查均通过。Windows 首轮 HTTP 测试夹具未关闭部分已接受连接，迟到的资源警告进入模板 CLI 的捕获输出，补齐测试监听器关闭流程后整套复跑通过。 |

日志位于 `.local/b1/platform-docx/` 的 `windows-doc-toolkit-six-operations-clean.log` 与 `linux-doc-toolkit-six-operations-clean.log`。本节使用本机经公钥校验的合成签名票。正式门户的精确版本和同候选真实运行单独记录。

## 平台适配定向回归

Windows JDK 21 使用同 reactor 的公共契约、Authority 与 Skill 构建。公共票据 3 项、Authority 8 项、Skill 80 项均通过，零失败和跳过。覆盖精确操作与连接坐标、写意图留在原运行输入、文档 MIME 和扩展名、multipart 必填文件和可选模板、出站授权及受控产物交接。命令和逐项结果见 `.local/b1/platform-docx/windows-document-six-java.log`。

## 正式 IAM 发布和同候选运行

六项候选使用独立的本机 PostgreSQL 16.16、Redis、MinIO、Authority、Gateway、App、Engine、Skill、Model 和 Monitor。平台服务候选提交为 `f5f441a3`，Engine 使用 `d6b9bc0c`，Engine JAR SHA-256 为 `ebb5879830c2e66b3fc59fedf224258734ad4f8054bf38931b9afbea6efa2f38`。文档服务使用 `9b68d290` 的锁定 Linux 源码层。平台与文档服务均监听本机回环。外部 `deepseek-flash` 只用于正式技能选型，输入为显式标记 `public` 的合成问题、参数和占位引用。实际文档字节、运行与审批留在本机，E2 未参与。

在独立专库通过正常门户批准同一个 `doc-toolkit@1` 连接档案和环境绑定，环境为 `test`。六项分别取得相应操作授权。各技能在缺同摘要预检时发布被拒，补齐正式预检及选型后正常发布，外部模型选型各为 1/1。

| 普通发布的技能 | 技能版本 ID | 冻结 SHA-256 |
| --- | ---: | --- |
| `doc_docx_read@1` | 15 | `ef1b0deecd30ad66b2097b90f9de37683b0944692e3770bcf2aa45886079cd49` |
| `doc_docx_write@1` | 16 | `cb8b6ae073bbeaa1c0406633971744d001943c34ad16dc0b55f74198a6ca3cb8` |
| `doc_xlsx_read@1` | 17 | `13116063d18ba4fde079c30a1b8680a9717bde7c3f7a33682ca4326de9fabc3e` |
| `doc_xlsx_write@1` | 18 | `df7bff3ca398129106e1c0d04d8a2801d2fbb67a4741feedd37c3b450d783f9b` |
| `doc_pdf_extract@1` | 19 | `eece7288198a3f868a5e5d05ebd1fa2c728140c1bf24041b801e3c9ec8331355` |
| `doc_pptx_read@1` | 20 | `15998c08f9ff900d02dd2b5f3a6094ae02fa20533e8c29d95099aa64f90d8458` |

`builtin_docx_pilot@1` 候选 SHA-256 为 `8d015af855eea7f076f828f54a76f9563f728e41c58bc701cc29423362d0a713`，评测 `er_1ec5a068-b014-4623-84bd-54d1fac1b10b` 为 `ACCEPTED`，通过正常预检并正式发布。

| 运行 | 核对结果 |
| --- | --- |
| 四项只读计划 `task-9d663571d3d747b4ad55` | 四项均 `FORMAL`、`isMock=false`、`SUCCEEDED`，与上述技能版本 ID 和摘要一致。结果核对 DOCX 5 块、XLSX 六单元格类型、PDF 正文页及空正文扫描页、PPTX 两页。另一主体读取任务结果 403，文档读取调用新增 0。 |
| 正式 XLSX 写入 `task-909b3f77a2384cf3b9fc`，调用 9 | App 范围的独立审核通过后写入、归档、下载。MIME、扩展名、4,890 字节及 SHA-256 `a27785a60876ee7957452989fd98edce4cac6fed92a94d6f383c0585fc32b5fa` 与回执一致。验证 A1 为文本、B1 为数值、C1 为公式。未授权审批 403，错摘要 409，重放审批返回原回执，另一主体下载 404。 |
| 正式 DOCX 模板写入 `task-ddf82be9215a49b4a89f`，调用 11 | 审核前文档写入请求 0，独立审批后仅一次正式写入。核对模板段落及表格、MIME、扩展名、36,795 字节及 SHA-256 `9b650e602abaaaf65434c06f4f6dad9f289abfd46a52bae5cf2766134ad338d4`。重复审批去重，另一主体下载 404。 |
| 正式损坏 XLSX `task-53c7916b063e4545950e` | 阶段任务失败。文档服务实际返回 HTTP 400 `DOCUMENT_INVALID`，无生成文件。 |

首轮四项读取并发提交时两项触发文档服务既定的双工作槽限额，返回 HTTP 429 `QUOTA`。正常计划按依赖顺序复跑通过，保留原限额和失败记录。正式日志位于 `.local/b1/platform-docx/formal-six-formats-registry.log`、`formal-six-formats-runtime.log` 及同目录 `live-external-formats/doc-toolkit.log`。
