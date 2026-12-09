# U11 证据索引（组件接入收尾与视觉打磨 + 中文/JSON 剩余域收尾）

- 基线：分支 `feat/u-batch-20261209`；实测开始时 HEAD `f47016c8`（阶段二收口），取证与提交时 HEAD 已被并行泳道推进至 `e961097c`（U13 两笔 + U04-fix，均在同工作区并行交付并先落提交）。本卡全部改动叠加其上，未覆盖任何并行泳道文件。
- 回归对照口径：**同 HEAD stash 对照零新增失败**（并行泳道改动了总例数与个别断言，跨 HEAD 直接对比不成立）。
- 判据口径：09-阶段三测试清单 §2 T-U11 十三项 + §3 剩余域收尾清单（本卡范围以此为准）。

## 逐判据表（T-U11 十三项）

| # | 判据 | 复现命令/证据 | 原始输出/截图 | 结论 |
| --- | --- | --- | --- | --- |
| 1 | el-empty 业务页命中 0 | `cd web && grep -rn "el-empty" admin/src webapp/src` | U11-01-el-empty-grep.txt | **命中 0**。基线 14 文件全部换 EmptyState（三态+CTA 按页面语义：错误→刷新重试、筛选无匹配→清除筛选、引导创建→页面主 CTA 或说明性无 CTA） |
| 2 | 原生 confirm 全仓 0 | `grep -rnE "(^|[^.a-zA-Z])confirm\(" …｜grep -v DangerConfirm.ts` | U11-02-confirm-grep.txt | **命中 0**。DebugPanel.cancel/NamedInputs.remove→confirmDanger（后果说明+危险红钮）；assistant.js runtime.ts→`widget.confirmBar` 轻量确认条（Shadow DOM 内、tokens 同源、语义对齐 DangerConfirm；同容器重复唤起旧条按取消结算） |
| 3 | ErrorBanner 吸顶/中文/traceId 折叠 | 走查清单（下注） | 走查 U11-03 | ErrorBanner 重做为持久吸顶错误位（position:sticky top:0 于最近滚动容器，长页滚动到底仍可见）；主文案经 dictErrorSummary（已知码给中文处置文案，码收折叠）；traceId 收「详情」折叠+一键复制；错误态随组件销毁不持久（刷新不误报）。PageError 恢复为持久错误位（不再退化 toast），全站 `<PageError :error :trace>` 接入点零改动获得新行为 |
| 4 | StatusTag 双通道+reduced-motion 静止 | 目检截图（评测中心状态列三色） | T-U11-04-StatusTag双通道三色.png | 6px 色点+中文双通道（U16 交付组件，本卡扩大接入：integration 面板、诊断面板、debug-panel 运行条/节点表、CapabilityPackages 页）；RUNNING 脉冲 1.6s+`prefers-reduced-motion` 静止（组件既有实现，本卡回归确认） |
| 5 | 主题三态 | admin 顶栏三选弹出（浅色/深色/跟随系统） | U11-05a-主题三选弹出.png、T-U11-05-深色主题与环境绑定SchemaForm.png、U11-04-theme-storage.txt | **admin 端三选已由并行泳道 U13-b（aad31e81）交付**（同卡面 §2.7 同一改动，本卡不再重复改形）；webapp 维持二态翻转=U13-b 在 tests/f4-04-responsive-light.test.ts 的断言口径（提交说明明示"webapp=保持 toggleTheme 二态"），本卡遵从不覆盖。theme 三态落 localStorage（auto 档 removeItem）+系统切换跟随为 shared/theme.ts 既有实现（回归确认）。对比度：本卡完成 tokens.css 全部"自定待评审"token 复核定稿（见 U11-09-tokens-final.txt：暗 #fcd34d/亮系基色对白底 4.5–7.7:1、--st-suspend-text 暗底 12.6:1） |
| 6 | 命令面板搜实体 | 输入 satellite（mock 控制台 25190） | T-U11-06-命令面板实体三组命中.png、U11-05b-命令面板页面组.png | 三组实体命中：智能体（卫星规划助手）/技能（卫星目录查询）/运行（run-101），结果分组（页面/智能体/技能/运行），↑↓/Enter/Esc 键盘可达不变；实体读权限沿用 apps/skills/runs 三页 accessDecisionByKey 门；数据源 GET /admin/apps、/admin/skills、/admin/runs/page?page=1&size=50（管理台投影，与 RunList 同源；卡面所述 /v1/runs 的管理台等价端点） |
| 7 | 评测报告图表化 | 代码走查+单测 | 走查 U11-07 | EvaluationReport 重做：统计卡×6+通过率环形图（echarts PieChart 按需注册，chart.ts 增补）；用例表格（用例 ID/断言/通过/归因/原因(reasoneCode 中文兜底)）可按 全部/通过/失败/安全 筛选；预期/实际输出进 el-drawer+CodeViewer；「完整报告 JSON」裸 pre 删除→下载按钮（Blob，内容不变）。mock 控制台报告详情数据缺失（undefined 应用行）未出图，呈现逻辑由 evaluation 相关单测覆盖（全部通过） |
| 8 | debug-panel 按类型渲染 | 代码走查 | 走查 U11-08 | 事件流按类型渲染：消息类=气泡行（相邻 CHUNK 合并）/tool=ToolCallCard 行/生命周期=灰条（类型中文名）；原始 JSON 收行级「JSON」展开；paused 检查器=键值表+CodeViewer（裸 pre 删除）；运行条/节点表状态换 StatusTag |
| 9 | 图标注册表+动效 token | `grep -n "motion" web/shared/tokens.css`、`grep -rn "groupIconOf" web/admin/src/AppShell.vue` | U11-09-tokens-final.txt | shared/icons.ts 注册表在位（分组五图标自 AppShell 收编单点/节点十类型与 U06 TYPE_COLORS 同源同值/工具栏刷新·列配置·导出/消息卡工具·计划·任务/主题三态）；tokens.css 增 `--motion-fast 120ms/--motion-base 200ms/--motion-ease`，应用于分组箭头（fast）、双端抽屉（base）、integration 与能力目录卡片 hover（fast）；全部动效被 tokens.css 尾部 `prefers-reduced-motion: reduce` 全局开关兜底；同文件 7 处"自定待评审"注释定稿移除 |
| 10 | webapp demo 收敛 | `?demo=1` 或 `VITE_DEMO_MODE=1` | 走查 U11-10 | demoFlowFor 仅在 demoFlowEnabled() 为真时装配（URL `?demo=1` 或构建期 `VITE_DEMO_MODE=1`）；默认真实 API；演示内容出现时 AssistantChat 页头挂「演示数据」徽标（data-testid=demo-badge） |
| 11 | 剩余域 JSON textarea 清零 | grep + 归口说明 | U11-11-json-textarea-grep.txt | 09 §3 清单 19 处全部改 SchemaForm/行编辑（源码模式兜底保留）；业务表单 JSON 录入命中 0；清单外既有 JSON 录入按归口说明记录（SkillDetailPage/ResourceDetail/NamedInputs raw 输入） |
| 12 | DataPage 接入 | 目检截图 | T-U11-11-12-连接档案SchemaForm与DataPage.png | 四面板接入：连接档案/环境绑定（DataPage 四段+状态字典筛选+chips）、体验编辑、诊断（四段；表格内容挂 .page-scroll）；配置发布/接入档案既有接入未动 |
| 13 | 回归零新增 | `npx vitest run`+`npx vue-tsc --noEmit` | U11-13-vitest.txt、U11-13-vue-tsc.txt | vue-tsc 零错误；vitest 721/723，2 失败均非本卡（semantic-product-mounts=既有豁免；quick-build=并行 U04-fix 在 HEAD 上即失败，stash 对照实证）。本卡随行为更新 2 个测试文件（见 vitest 证据） |

> 走查注：#3/#7/#8 的长页吸顶录屏与运行详情错误触发属负责人阶段测试（09 §1 本机 Runbook）；本卡交付静态走查清单与代码锚点，截图证据覆盖 #4/#5/#6/#12。

## 中文/JSON 剩余域收尾（09 §3）

- **19 处 JSON textarea**：全部 SchemaForm 化（判据 #11，见 U11-11-json-textarea-grep.txt 归口）。
- **中文显示遗留域**：
  - integration 五面板：状态（StatusTag/dictValue integration.status/diag.status/release.status）、错误码（ErrorBanner→dictErrorSummary 主文案中文、码收折叠）；环境枚举与接入等级经 `integration-console.ts` 本域映射表出中文（生产/预发/测试/开发；L0 独立助手…L3 最小身份适配，值保持契约原值载荷不变）。
  - CapabilityPackages：bindingStatus/verificationStatus 本地映射（已解析/待解析；未评测等）。
  - debug-panel 事件类型：面板本地 EVENT_LABELS 表（运行启动/输出增量/工具调用完成…，漏配兜底原值）。
  - onboarding 步骤/assets 四页：el-empty 替换+既有中文映射保持（无英文枚举直出）。
  - **dict.ts 单源约束**：dict.ts 在本卡禁改清单（只消费）。上述无既有字典域的枚举（engine 事件类型/环境/等级/能力包状态）以"页面域本地常量表+漏配兜底"过渡，未英文直出；后续批次登记 dict 域后收编（键形与 dict 一致，迁移成本低）。此为冻结约束下的归口折衷，非终态。

## 遗留与豁免声明

1. `semantic-product-mounts` 持续豁免（外部 ontorepo ENOENT）。
2. `quick-build.test.ts` 一例失败：并行泳道 e961097c（U04-fix）在 HEAD 上即失败（stash 对照实证），归口泳道 G 收口；本卡禁改该文件。
3. webapp 顶栏主题三选：遵从 U13-b 提交的断言口径（webapp 保持二态翻转）；admin 三选已交付。若产品要求双端三选，需 U13 口径变更后另行小卡。
4. 评测报告环形图/吸顶错误条/事件流的动态行为录屏证据留待负责人阶段测试（09 §1 Runbook，本机执行）。
5. SkillDetailPage 输入/输出 Schema 与 ResourceDetail 试渲染变量等清单外 JSON 录入，归口技能表单线（U06/U07）后续批次。
