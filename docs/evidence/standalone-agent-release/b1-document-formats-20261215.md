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
