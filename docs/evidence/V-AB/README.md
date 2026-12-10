# V 批 A、B 开发复测（2026-12-11）

本机开发环境，管理台 15173、门户表单 15193、webapp 15174，模型为确定性 fixture。以下区分本次实测、沿用证据与尚未满足的判据。未作验收签认。

## A 管理台

| 编号 | 操作 | 期望 | 实测与证据 |
| --- | --- | --- | --- |
| A-01-1 | 导入接口文档 | 操作与只读契约卡正确 | 沿用同批 [操作](../V-retest/A-new/operations.png)、[契约卡](../V-retest/A-new/cards.png) |
| A-01-2 | 下拉连续添加两个模型节点 | 节点不重叠 | [9 个增至 11 个](added.png)，浏览器逐一比较矩形 |
| A-01-3 | 拖动画布既有节点至另一节点中心 | 就近避让 | 初测重叠，原实现只处理从节点库拖入。修复后[避让](moved.png)，一次撤销恢复所有节点位置。[坐标](canvas.json) |
| A-01-4 | 创建专用流程草稿，连接开始和结束，保存后进入调试 | 校验通过、有调试输入区 | [保存校验](saved.png)、[PUT 200](flow.json)、[调试区](debug.png)。未发布，核对名称、修订号 2 后[删除本次草稿并回读 404](cleanup.json) |
| A-02-1 | 查看 GUIDE、新建和编辑入口 | 4 篇与入口可用 | 沿用同批 [列表](../V-retest/A-new/guide.png)、[新建](../V-retest/A-new/guide-create.png)、[编辑](../V-retest/A-new/guide-edit.png) |
| A-02-2 | 模板新建与试渲染 | 五段分区、中文插值 | 沿用同批 [分区](../V-retest/A-new/prompt-create.png)、[响应](../V-retest/A-new/render.json) |
| A-02-3 | 切换分页、编辑并重载 | 20/50/100、保存回显 | [修复前](model.png)缺少编辑入口，分页大小单向绑定。补管理员编辑入口，复用 PUT，保留列表未公开的 Tokenizer 地址和所属供应商。真实新建专用条目 5，[修改名称后重载](model-readback.png)，[核对后停用](model.json)。大列表另用浏览器拦截的 61 条数据验证实际显示 20、50、61、20 行，取消不修改原值 |
| A-03-1/2/4 | 运行趋势、健康下钻、统计 | 出数并预填搜索 | 沿用同批 [请求和页面值](../V-retest/A-ui/checks.json) |
| A-03-3 | 500 条中筛选近 24 小时、developer-v12、运行结束 | 三个标签、只读抽屉、CSV 行数和编码一致 | [页面](audit.png)遮盖载荷，[结果](audit.json)为 48 条、48 数据行、UTF-8 BOM 和中文正常。未保存原始审计 CSV |
| A-03-5 | OPERATOR 访问服务管理 | 可达且读接口 200 | [页面](roles/operator-services.png)、[状态](roles/menu-summary.json) |
| A-04-1 | 五种角色登录菜单 | 20/8/0/7/0 | [实际符合](roles/menu-summary.json)，角色顺序为 ADMIN、BUILDER、APPROVER、OPERATOR、USER。沿用 U14 本机 dev-hmac 测试票据方法，仅替换开发登录返回，后续请求走真实服务 |
| A-04-2 | 越权探针 | 三种拒绝与审计 | **未满足**。见下方说明 |
| A-04-3 | 门户态表单，正确密码、错误密码、不存在账号 | 200 换票、统一 401 | [成功](fallback.png)、[拒绝](incorrect.png)、[状态与错误码](portal.json)。再次成功登录清零 |
| A-04-4 | 随机不存在账号连续五次失败 | 第五次 429 | [页面](limited.png)、[响应摘要](portal.json)、[历史审计](../V-05/live.txt) |

A-04-2 按 A 级待核。见[角色探针与追踪号](roles/menu-summary.json)。USER 对模型条目提交空写请求返回 403。OPERATOR 打开智能体管理深链被前端拦截，另测读取模型条目返回 200。BUILDER 可读取同租户 ap-build-assistant，不能据此证明跨工作区拒绝。未取得三条对应拒绝审计。需在有工作区划分的 IAM 环境复测，并核对服务端拒绝日志。参见 [U14 已记录的模式差异](../2026-12-09-U14/README.md)。没有为满足计数调整现有授权策略。

## B 嵌入端

| 编号 | 操作 | 期望 | 实测与证据 |
| --- | --- | --- | --- |
| B-01 | 直开根路径 | 缺少应用编码提示 | [根页](root.png) |
| B-02 | 构建助手两次只读任务 | 从受理推进到成功 | [数据库事件序列](events.txt)均有受理、步骤就绪、开始、完成、任务成功。浏览器核对终态，未逐帧断言中间态 |
| B-03 | 核对两轮用量条 | 四项可按详情复算 | [首轮](task1.png)与[详情](task1.json)、[次轮](task2.png)与[详情](task2.json)。每轮输入 20、输出 232、窗口 32000、占用 1%，按秒取整后分别约 33、39 tk/s。[另两轮数据库对照](../V-C/usage-db.json) |
| B-04 | 同会话再发并切换新会话 | 累计且新会话清空 | [次轮](task2.png)累计输入 40、输出 464、2 轮，小计仅一处。脚本断言切换后清空 |
| B-05 | 带回草稿 | 目标和模式恢复 | [第二轮目标、AGENT](reissue.png) |
| B-06 | 普通会话发问并刷新 | 回复保留 | [会话](chat.png)，脚本断言实时与重载文本一致 |

B-03 初测在速度复算处失败，任务详情只有创建时间，卡片取浏览器当前时间，重开会改变速度。现从同一任务记录返回带时区的 createdAt、updatedAt，旧响应缺少有效时间时隐藏速度。速度是输出量除以任务创建至最后更新的时长估算，包含排队与工具耗时。

## 回归与复现

[结果摘录](regression.txt)。前端全量修改前 763/764，修改后 764/765，vue-tsc 退出 0。唯一失败仍为 semantic-product-mounts.test.ts 读取相邻仓库 ReleaseHubView.vue 时 ENOENT。仓库 AGENTS.md 要求隔离，保留失败，不复制外部源码或跳过断言。

引擎用 JDK 21 和独立空 PostgreSQL 测试库 agent_platform_vab_clock_test。先在该测试库执行 model-gateway/src/main/resources/db/migration/V300__models.sql，提供任务详情用量查询依赖的 model.entry。纯引擎迁移缺此表，无法执行该查询。设置 ENGINE_PG_TEST=true、ENGINE_PG_URL 指向该独立库、AGENT_DB_USER 和 AGENT_DB_PASSWORD 后，在仓库根目录执行下列命令。测试会清理测试数据，勿指向联调库。

    mvn -o -pl engine-runtime -am test "-Dtest=TasksApiTest" "-Dsurefire.failIfNoSpecifiedTests=false"

新增跨午夜时间断言在修改前失败，修复后全类 8 项通过。浏览器在仓库根目录执行下列脚本均退出 0。可设 V_SMOKE_DIR 指定新的截图目录。画布脚本依赖本机 U09 样例布局，不保存。模型脚本拦截条目读写。最后两条在本机创建测试任务和会话。

    node web/tests/v-canvas-browser.mjs
    node web/tests/v-model-browser.mjs
    node web/tests/v-session-usage-browser.mjs
    node web/tests/v-chat-browser.mjs
