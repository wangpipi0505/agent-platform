# E2 工作台直接登录验证

2026-12-02，E2（`192.168.1.2`）。authority-service 与 frontend 使用 `portal-login-20261202-1f37906e`，二者来源提交 `1f37906e5c4e0da2b25983da961c84b562b10d0d`。app-management、engine-runtime、skill-registry、model-gateway、monitor 与 platform-gateway 继续使用 `cand-20261201-edaced1b`，重建前后容器 ID 相同。核对时八个容器均 healthy。

| 验证项 | 结果 |
| --- | --- |
| 独立浏览器打开旧控制台地址 | 从 `http://192.168.1.2:18091/console/` 自动进入同路径 HTTPS 并显示登录表单 |
| 真实目录验证码 | `GET /auth/browser/captcha` 200，页面加载 user-mgmt 的验证码 |
| 正常登录和继续访问 | 实际填写目录账号、密码、验证码，登录 204，显示当前身份，刷新仍可打开控制台 |
| 同源助手 | 从旧助手 URL 进入 HTTPS，使用同一浏览器会话，显示会话对话入口 |
| 退出和刷新 | 退出 204，浏览器会话 Cookie 清除，刷新显示登录表单 |
| 未登录、异源请求和明文入口 | 新会话读取 401，异源登录 403，HTTP 访问浏览器登录接口 404 |
| 会话 Cookie | Secure、HttpOnly、SameSite=Strict |

Chromium 通过指向部署证书的公钥指纹验证 E2 内网 HTTPS，无全局证书配置变更。普通客户端需先配置信任。首次实测目录记录登录成功，客户端收到 503，随后重试成功。部署以现有目录读取超时配置将 E2 从 2000ms 调至 6000ms，再复验完整链路。测试回执仅保留状态和断言，不含口令、验证码、会话票据或 Cookie 值。R-22 正式发布门禁待核对。

## 本地验证

| 验证项 | 结果 |
| --- | --- |
| `authority-service` JUnit | 81 项，79 通过，2 跳过，0 失败，0 错误 |
| Vue/TypeScript 类型检查 | `vue-tsc --noEmit` 通过 |
| 前端 Vitest | 84 个文件，641/641 通过 |
| 构建 | Maven 打包通过，三套门户模式前端包构建成功 |
| 部署 | E2 Compose 配置解析、Nginx 配置测试、TLS 证书比对和回退点核对通过 |

[浏览器断言回执](browser-result.json)
