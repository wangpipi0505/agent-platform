# doc-toolkit 本机验证

台账 21 的验证入口使用固定 Linux amd64 Python 3.12.16 基础镜像和十项带 SHA-256 的直接／传递依赖。容器只执行契约和文档金样测试，无监听端口。实际 HTTP 服务及平台发布由 22、23 添加。

在仓库根目录运行。Windows 本机使用 Python 3.14 amd64，Linux 使用 Python 3.12 amd64。

```powershell
python -m venv .local/document-toolkit/verify
$docToolkitPython = '.local/document-toolkit/verify/Scripts/python.exe'
& $docToolkitPython -m pip --isolated install --only-binary=:all: --require-hashes -r deploy/doc-toolkit/requirements.lock
& $docToolkitPython -m pip check
& $docToolkitPython -m unittest discover -s deploy/doc-toolkit/tests -v
docker --host npipe:////./pipe/docker_engine compose -f deploy/doc-toolkit/compose.yaml config --quiet
docker --host npipe:////./pipe/docker_engine compose -f deploy/doc-toolkit/compose.yaml --profile verification run --rm --build golden
```

两个 DOCX 样本由本项目自拟，用于查阅标题、段落、表格、A4 宽高、跨 run 的模板替换与格式保留。期望结果保存在 [金样断言](../../contracts/document-toolkit/fixtures/docx-golden.json) 中。金样容器不使用业务文件、凭据和平台存储。 [线协议](../../contracts/document-toolkit/openapi.json) · [第三方许可](../../docs/licenses/doc-toolkit.md)
