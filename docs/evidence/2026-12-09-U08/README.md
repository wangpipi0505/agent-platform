# U08 证据索引（列表页专项治理——查询/分页/列/加载态）

- 基线：分支 `feat/u-batch-20261209` @ `a5794c64`（实测：2026-12-09 @ a5794c64）
- 实现锚点：DataPage 扩展（`web/shared/components/DataPage.vue`：列显隐齿轮+storageKey/jumper 跳页/共 N 条）；新组件 `web/shared/components/TableSkeleton.vue`（行模板×5 骨架屏）；新 hook `web/shared/hooks/useDataPageColumns.ts`（localStorage 按页面键）、`web/shared/hooks/useLocalSort.ts`（sortable=custom 本地排序）；10 页接入。

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U08-01 覆盖面 | `grep -rn '<el-table' web/admin/src --include=*.vue` 于 10 页命中明细 | `U08-01-03-grep.txt` | 10 个手拼页全部改造为 DataPage 消费：AppsPage/ProvidersPage/ModelEntriesPage/ModelManagementPage/PromptTemplatesPage/AuditPage/EvaluationsPage/ServiceManagementPage/CapabilityPackagesPage/integration-IntegrationProfilesPanel。10 页内 el-table 命中均位于 DataPage 四段结构内部（表格段/详情内嵌表）；CapabilityPackagesPage 为 0 命中（卡列表，无表格）。assets 四页（McpConnections/Rules/Plugins/Memories）已接 DataPage，复核通过：分页规格 DataPage 单一 20/50/100、筛选=chips 即筛（规则/记忆）、骨架屏齐备；RunDetail 内嵌列表复核不重做。**豁免声明（D02）：onboarding 页面明确排除在本卡之外**（`web/admin/src/pages/onboarding/*` 含 el-table 的 OnboardingTemplatesPage/FieldMappingStep/AssistantLaunchStep/ConnectionCheckStep 不在本卡覆盖面，随 U04 引导域治理）。 |
| U08-02 筛选规范 | 目检 3 页截图：`docs/evidence/2026-12-09-U08/U08-02-*.png` | `U08-02-audit-select-chips.png`（审计：事件类型下拉 12 项字典枚举 + chip「事件：运行启动 ×」+ 清空全部）、`U08-02-apps-select-chips.png`（智能体：状态下拉 6 项 + chip「状态：已发布 ×」+ 服务端筛选生效 6→4 条 + 更多筛选折叠 + 列设置）、`U08-02-services-select-chips.png`/`U08-02-services-chips.png`（服务：运行状态下拉 6 项 + chip「状态：运行中 ×」+ 筛选无命中空态带「清空筛选」CTA） | 抽 3 页状态/类型筛选均为下拉枚举（选项经 dictOptions()/既有 service-admin 映射键集合生成）；已生效筛选 chips 回显、单项可移除、可一键清空 |
| U08-03 分页规格 | `grep -rn 'page-sizes.*12' web/admin/src` | `U08-01-03-grep.txt`（改动前 HEAD=6 命中 → 改动后 0 命中） | 命中=0；全站 `:page-sizes` 仅 `[20, 50, 100]`（DataPage 默认+ModelManagement 内嵌分页）；DataPage layout=`total, sizes, prev, pager, next, jumper`（共 N 条+跳页）；admin 入口挂 element-plus zh-cn locale（分页组件文案出中文「共 N 条/20条/页/前往 N 页」） |
| U08-04 基准步数 T-U3 | 分步清单（口径=一次可交互动作=1 步），浏览器实操作步验证 | `U08-04-TU3-steps.md` | 智能体管理页按状态筛选（2 步）+翻页（1 步，控件可交互；mock 数据量无第 2 页）+行内链接定位记录（1 步）= **4 步 ≤ 5 步** |
| U08-05 回归零新增失败 | `cd web && npx vitest run`；`cd web && npx vue-tsc --noEmit` | `U08-05-regression.txt`、`U08-05-vitest-tail.log` | vitest：**656 passed / 1 failed，与基线（656/1）完全一致，零新增失败**——唯一失败为既有环境性失败 `semantic-product-mounts.test.ts`（ENOENT 外部 ontorepo 路径，基线同败，按编码与交付规范 §3 豁免）；被改造页面既有断言（resource-workbench 列宽锚点/app-governance-visual/manifest-panel/prompt-template-creation/configuration-pages 挂载/asset-pages/capability-package-page）适配后全绿。vue-tsc：0 error |

## 逐页达标表（筛选 / 分页 / 列 / 加载态四维）

| 页面 | 筛选（枚举下拉+chips） | 分页（20/50/100+总数+跳页） | 列（显隐/排序/tabular-nums/空值/行操作收纳） | 加载态（骨架屏） |
| --- | --- | --- | --- | --- |
| AppsPage | 状态=app.status 字典下拉；关键词常显；编码/领域/分类/标签收「更多筛选」；chips 6 键+清空全部；300ms 防抖即查（服务端） | DataPage 20/50/100 | 列设置 9 列（名称/状态/更新于/操作锁定）；当前版本/更新于本地排序；版本 tabular-nums；空值"—"；行操作=运行+「⋯」（复制/详情） | TableSkeleton busy 即显 |
| ProvidersPage | 状态=resource.status 字典下拉；chips+清空全部 | 同上 | 列设置 6 列；更新于排序；行操作=模型条目+「⋯」（测试连接/详情） | 同上 |
| ModelEntriesPage | 状态=resource.status 字典下拉；chips+清空全部 | 同上 | 列设置 6 列；更新于排序；操作 2 平铺（自检/详情） | 同上 |
| ModelManagementPage | 条目关键词筛选+chip；无枚举字段（供应商为 master 选择器） | 内嵌条目分页 20/50/100（>1 页时显示） | 条目表列设置 6 列；上下文/输出排序+tabular-nums；操作 2 平铺 | master/detail 双 TableSkeleton |
| PromptTemplatesPage | 状态=resource.status 字典下拉；chips+清空全部 | DataPage 20/50/100 | 列设置 6 列；变量计数排序+tabular-nums；操作 1 平铺 | 同上 |
| AuditPage | 事件类型=audit.type 字典下拉（U16 既有）；chips+清空全部 | 同上 | 列设置 6 列；序号/发生时间排序；序号 tabular-nums；操作者空值"—" | 同上 |
| EvaluationsPage | 状态=report.status 字典下拉；chips+清空全部 | 同上 | 列设置 6 列；通过用例（通过率）排序+tabular-nums；草稿版本 tabular-nums | 同上 |
| ServiceManagementPage | 运行状态=service-admin 既有映射键集下拉（不动 U16 字典）；关键词；chips+清空全部 | 新增 DataPage 分页 20/50/100（原无分页） | 列设置 5 列；PID/超时 tabular-nums；行操作=启动/停止+重启平铺、健康/日志/编辑/删除收「⋯」；空值 PID"—" | 同上 |
| CapabilityPackagesPage | 检索关键词 300ms 防抖即查+绑定状态下拉；chips+清空全部 | DataPage 结构承载（游标式"加载更多"，服务端无 total——`:total=null` 隐藏分页行） | 卡列表无表格（无列维度）；来源应用计数沿用 | TableSkeleton（首载） |
| integration/IntegrationProfilesPanel | 状态=integration.status 字典下拉；chips+清空全部 | DataPage 结构承载（`:total=null`，面板为 master-detail） | 修订内嵌表 tabular-nums；卡列表状态 tag 经字典 | TableSkeleton（列表首载） |

assets 四页复核（McpConnections/Rules/Plugins/Memories）：DataPage 消费、chips 即筛、骨架屏、20/50/100 规格均达标，本卡未改动（复核不重做）。

## 遗留与豁免声明

1. **onboarding 豁免（D02）**：`pages/onboarding/*` 列表不在本卡覆盖面（引导域 U04 治理），U08-01 判据按此口径声明排除。
2. integration 域内 ConfigReleasesPanel/ConnectionProfilesPage/EnvironmentBindingsPage 为控制台嵌入面板（配置域交付物，含既有挂载测试 configuration-pages.check.ts），不在卡面 10 页清单内，本卡未动；其发布记录小表后续如需对齐可随集成域卡片治理。
3. 服务端分页为后置卡（卡面 §5）；本批保留前端分页数据通道，useResourceList 分页规格已对齐 20/50/100。
4. AppsPage 类型列 mock 数据出现 `AGENT` 原值——字典 `app.type` 仅登记 CHAT/FLOW（AppPublicationService 白名单），mock 演示数据越出词表，按 U16 漏配兜底口径显示原值+console.warn，非本卡缺陷。
5. 空态 EmptyState 三态已随接入页对齐（filtered=清空筛选 CTA）；全站 el-empty 残留清理归 U11（G1 交叉项）。
