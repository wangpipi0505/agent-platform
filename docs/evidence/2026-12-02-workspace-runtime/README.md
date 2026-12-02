# E2 卫星规划助手正式运行与业务接入核对

2026-12-02 在 E2 打开智能体工作区的“正式运行”，使用真实 user-mgmt `admin` 登录，平台会话返回 `ADMIN`。应用详情返回已发布 v2。

修复前，应用详情加载期间的空对象让工作区提前挂载旧演示对话。在切换到正式组件前，对话发出 `GET /admin/apps/satellite-planning-assistant/planning-scenarios`，网关返回 403 `SYS-AUTH-403`。全局错误提示将该拒绝显示为账号无权限。[修复前浏览器记录](browser-red.json)

提交 `10e5606e` 让工作区等待应用详情加载后再挂载。修复后的浏览器通过验证码和 user-mgmt 登录，应用详情、版本列表、创建会话、会话回读、SSE 与发送均为 HTTP 200。页面收到 DeepSeek 回复 `E2_OK`，没有请求演示入口，页面无 403。数据库核对运行固定 v2，运行与模型调用均为 `SUCCEEDED`。[修复后浏览器记录](browser-green.json) · [运行与模型记录](run-facts.txt)

## 复测与部署

- `cd web` 后执行 `npm test`，85 个测试文件、651 项全部通过。
- PowerShell 设置 `$env:VITE_BROWSER_LOGIN_HTTPS_PORT='18443'` 后执行 `npm run build`，类型检查及三个前端构建通过。
- 从仓库根目录运行 `node docs/evidence/2026-12-02-workspace-runtime/verify.cjs`。指定已核验的 E2 公钥指纹 `E2_CERT_SPKI` 和本次测试账号的 `E2_BROWSER_TEST_PASSWORD`，按屏幕上的验证码输入结果。脚本不输出登录凭据。
- 首个构建遗漏 E2 浏览器登录端口，部署后浏览器回到门户提示。恢复先前前端，补齐构建参数，再部署 `workspace-runtime-20261202-10e5606e-login`。部署脚本核对 HTTPS 入口产物摘要和八个容器健康，七个后台容器 ID 一致。部署回退资料在 E2 的 `/home/agent-platform/workspace-runtime-login-20261202`。

## 接入业务软件

软件菜单链接可以填写 `https://192.168.1.2:18443/w/satellite-planning-assistant`。使用此入口的人员需要 IAM 中对应租户和应用的运行权限。

在软件页面内嵌入时，使用“集成与治理 → 集成控制台”，选择卫星规划助手。

1. 在接入档案中登记目标软件编码、环境、接入等级和实际页面源（协议、主机、端口），完成审批。已有扩展插槽可登记 L1，需要给网页加按钮可登记 L2。
2. 由平台管理员使用 `POST /admin/apps/satellite-planning-assistant/integration/credentials` 签发应用专属凭据，登记相同页面源、允许的业务用户和角色，并把可运行角色映射到 `AGENT_OPERATOR`。业务后端密钥配置保存一次性返回的凭据。
3. 在目标环境批准相应助手体验，创建、校验、批准并激活指向已发布 v2 的配置发布。业务软件后端从已验证的登录会话取用户和角色，带 ApiKey 与已登记 Origin 向平台 `POST /embed/ticket`，把 300 秒短票返回给已登录的宿主页面。页面加载 `/assistant.js`，经 `AIAssistant.init({endpoint, appCode, ticket, environment, configReleaseId})` 启动。
4. 用软件普通业务账号实测开会话、发消息、收到回复和核对应用版本。按宿主接入契约验证非登记来源或越权用户被拒绝。[短票契约](../../../contracts/assistant-host-ticket.md) · [宿主接入契约](../../../contracts/assistant-integration.md)

E2 数据只读核对发现，接入档案 `demo-integration-satellite` 属于 `satellite-demo`，`demo` 激活配置固定 v1。有效的 `space-visibility` 凭据仅登记 `http://127.0.0.1:8080`，其业务 `USER` 映射为 `AGENT_OPERATOR`。目标软件的实际页面源待登记，本次未签发凭据或激活 v2 外部配置，也未执行目标软件联测。R-22 正式发布门禁待核对。
