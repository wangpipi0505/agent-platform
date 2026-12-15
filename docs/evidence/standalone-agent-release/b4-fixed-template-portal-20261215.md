# B4 固定模板受控产物回执

2026-12-15 使用本机 D 盘隔离候选的 Gateway、Authority、技能服务和受控产物存储，按台账 29 完成固定模板的上传与下载。产物链候选为 `8127ab531696077074eefe5009f6dc8493f9a8dd`，包含 ZIP 下载扩展名映射。

| 检查 | 实测 |
| --- | --- |
| 自包含入口 | 将命令模块、渲染模块和已审核模板资产复制到空目录，在 Python 的 `-S` 模式运行。真实门户往返通过，所需依赖为 Python 标准库。 |
| 已审核模板 | 使用 `python-module@1`，模板清单 SHA-256 为 `908362eaaa0b1df12636829bac7340d3bbf543f6f7edcd8307b47d611a4d4c23`。生成 ZIP 后由原上传接口归档。 |
| 跨系统字节一致 | 初轮发现同一变量在 Windows 与 Linux 的 ZIP 编码分别为 460 和 459 字节。固定条目存储和文件元数据后，两边均为 482 字节、相同 SHA-256，模板清单摘要与成员文件内容仍可用原审核版本核对。 |
| 同主体上传及下载 | 真实门户提交 `POST /admin/artifacts` 成功。下载名 `art_51eebe14226d4057a7a5c57912b1946b.zip`，MIME `application/zip`，482 字节。上传回执与实得文件均匹配 SHA-256 `1d8ea822d4f3d264f9f4916b52eeef300c0bda5f15df33fdef9212759213fccf`。按同一产物编号执行只读复核也成功。 |
| 跨主体拒绝 | 两个主体的 `GET /auth/session` 均为 200。另一个同租户主体使用同一编号走正式下载，得到 404 `ARTIFACT_NOT_FOUND`。 |
| 路径与失败行为 | 非法模块路径退出 1。Windows 模板和命令用例共 10 项通过，覆盖摘要不符、输出路径越界、额外钩子、错误下载扩展名以及重定向拒绝。样板源码通过静态语法解析。 |
| 版本化代码提示词 | 在隔离目录通过原模板接口发布 `approved-code-text@1`，读回状态 PUBLISHED，冻结摘要 `df7b021349102587726567af7c34f7b936eba0a521dec9ad7e312f7ef7f7f821`。 |

本机保留 `.local/b1/fixed-template-windows-tests.log`、`.local/b1/fixed-template-windows-digest.log`、`.local/b1/fixed-template-portal-cli-stored.log` 与 `.local/b1/fixed-template-portal-prompt.log`。模板的失败路径和最初提示词发布见 [固定模板预验](b4-fixed-code-template-preflight-20261215.md)。E2 访问为零。

## 正式门户提示词渲染

在原 `8127ab53` 候选，查询同一发布版本成功，渲染请求返回 403 `SYS-AUTH-403`。补齐既有渲染端点的精确门户路由，并在应用侧复用模板编辑权限。验证使用从 `8127ab53` 归档后只加入这两处改动的本机 Authority、Gateway 和 App 小候选。

编辑者渲染 `approved-code-text@1` 返回 200，响应中的语言和任务变量均已替换。只读主体能用 200 查询版本列表，渲染返回 403 `PLATFORM_CAPABILITY_DENIED`。编辑者缺少必填变量时返回 400 `TEMPLATE_VARIABLE_INVALID`。路由专测 1 项通过，包含方法、版本和路径的拒绝用例。实机回执见 `.local/b1/prompt-render/iam.log`。
