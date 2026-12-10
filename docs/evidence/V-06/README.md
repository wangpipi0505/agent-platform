# V-06 服务健康下钻

| 编号 | 操作 | 期望 | 证据 |
| --- | --- | --- | --- |
| 1 | 携带 q 进入 | 预填并按编码忽略大小写过滤 | [Chrome 实页](services.png)显示 engine 和筛选标签。现场无登记服务，命中行由组件测试验证 |
| 2 | 同一页面切换 q，再移除 | 按名称重筛、返回首页、移除后展示全部 | web/tests/service-query.test.ts，真实 SFC setup 和响应式路由夹具 |
| 3 | 不带 q 进入，手动输入、清空 | 初始不过滤，手动筛选可用 | 同上 |

修改前首次进入断言期望 GATEWAY，实际为空。修改后在 web 目录运行以下命令，4 文件 29 项通过，含 V-04 字典与 U15 审计回归。

    node node_modules/vitest/vitest.mjs run tests/service-query.test.ts tests/service-admin.test.ts tests/dict.test.ts tests/u15-audit-statistics.test.ts --testTimeout=20000

[全量回归](../V-04/regression.md)
另从[运行中心健康卡](health.png)实际点击，跳至[服务管理](drill.png)，断言输入值与链接 q=app 一致。
