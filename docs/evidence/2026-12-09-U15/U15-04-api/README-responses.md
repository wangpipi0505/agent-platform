# U15-04 聚合端点角色与上限——经网关（18080→monitor-u15 18086）响应记录
# 时间: 2026-12-10T03:10:00Z  数据库: agent_platform_u01_e2e  令牌: dev-hmac 本地铸发(u14-mint 口径)

## GET /admin/operations/trend?hours=49&days=7  (ADMIN, 期望 400 窗口上限)
{"code":"OPS_TREND_WINDOW_INVALID","message":"趋势窗口必须在1-48小时、1-30天之间","data":null,"traceId":"2f9c4da7-0a2d-49cf-9053-278eb504fce8","userMessage":"趋势窗口必须在1-48小时、1-30天之间","category":"PARAM","retryable":false}
[HTTP 400]
## GET /admin/operations/trend?hours=24&days=7  (USER, 期望 403)
{"code":"SYS-APP-4031","message":"当前账号没有此操作权限","data":null,"traceId":"c316254e-c575-4433-a1c6-3a2b0e84e958","userMessage":"当前账号没有此操作权限","category":"AUTH","retryable":false}
[HTTP 403]
## GET /admin/statistics/portrait?days=7  (OPERATOR, 期望 200 只读)
portrait-operator.json 已存 [HTTP 200]
## GET /admin/statistics/portrait?days=7  (USER, 期望 403)
{"code":"SYS-APP-4031","message":"当前账号没有此操作权限","data":null,"traceId":"445b9a9d-6215-4c2f-8a37-6816ddbf5e1d","userMessage":"当前账号没有此操作权限","category":"AUTH","retryable":false}
[HTTP 403]
## GET /admin/statistics/portrait?days=31  (ADMIN, 期望 200 且 days 夹取=30)
响应 days= 30
## GET /admin/operations/trend?hours=24&days=7  (ADMIN, 走查栈旧引擎→502 降级响应)
{"code":"OPS_TREND_SOURCE_UNAVAILABLE","message":"运行趋势来源暂不可用，请稍后重试","data":null,"traceId":"18f835e0-b823-42bc-9b9a-342bf34b8da1","userMessage":"运行趋势来源暂不可用，请稍后重试","category":"TRANSPORT","retryable":false}
[HTTP 502]
## GET /admin/statistics/portrait?days=7  (ADMIN, 完整响应见 portrait-admin.json: evaluations 实数/skills-models 来源级降级)
