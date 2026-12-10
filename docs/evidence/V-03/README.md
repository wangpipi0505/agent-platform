# V-03 本地副本与任务用量

| 编号 | 操作 | 期望 | 实测 |
| --- | --- | --- | --- |
| 1 | 临时 demo 用户登录后 GET 原件 | 原件不变 | v1、草稿修订 1，复制前后候选摘要相同。仅通过 API 读取源配置。[回读](readback.txt)确认四次短时测试映射均已停用 |
| 2 | local-v12 新建并 PUT 配置 | 保留提示词，按目标租户重绑 | 原件无技能引用。旧模型别名换为本机 fixture 条目 1，maxTurns 迁入 context，补 message 输入和 EDITOR 守卫。目标草稿修订 2 |
| 3 | 评测、预检、确认演示环境并发布 | ACCEPTED、预检通过、版本 1 | 首次预检遇应用重启返回 502，重试成功，见[回执](publish.txt) |
| 4 | 提交问候任务、读取用量 | SUCCEEDED 且接口和模型回执一致 | 首轮任务成功但回执为空。补齐本地模型请求 include_usage 时的 SSE 尾帧后，[复测](usage.txt)输入 10、输出 4、调用 1 次、窗口 8192。[数据库对照](readback.txt) |

[应用入口](http://127.0.0.1:15174/satellite-planning-assistant-lv12)。仅验证本机演示链路。计数沿用 fixture 固定输入与输出字符数，不能用作真实模型计费或业务能力证明。未移动原件或修改原件外键。

在工作树根目录执行以下命令。复制脚本从进程环境读取 V03_USER、V03_PASSWORD（demo 登录），目标只用本机开发身份。已存在的不同配置不会覆盖。临时账号停用阻止后续登录，已签发票据按原有效期到期，未落盘。脚本测试及流式协议测试共 5 项通过。

    node --test scripts/copy-v03.test.mjs scripts/dev-fixture-model.test.mjs
    node scripts/copy-v03.mjs --confirm-fixture
