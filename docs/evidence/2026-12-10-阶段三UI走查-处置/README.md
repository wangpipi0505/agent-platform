# 阶段三 UI 走查（10 号）处置证据——开发侧（2026-12-10）

对应走查记录 §2 缺陷 S1–S6 的开发侧处置与证据索引（台账 v1.211/记录 168）；S3/S4/S5 的界面复走项由负责人执行。

| 编号 | 处置 | 证据 |
| --- | --- | --- |
| S1 U17 无证据目录 | 已建 `docs/evidence/2026-12-09-U17/`（README 逐判据 + regression.txt），随 d032d80c 推送——走查实测点 6670d9d1 在先、补建在后，记录 167 已声明 | U17 证据目录 |
| S2 U12 资产未发布 | ①平台补全（V321 双轨欠账）：`GuideExecutionAdapter`（kind=GUIDE 执行单元）+ `SkillCatalog.guideContract` 存侧四章（type/execution 只读/双 Schema/guard [BUILDER]+region 空），单测 3/3；②种子扩展：GUIDE 走与 TOOL 同链双证据门禁（受控调试连接测试→选型验收→发布），fixture 增 4 条指南选型路由，旧草稿按四章漂移自动升版；③应用发布判定修正（`app.status==='PUBLISHED'` 判据——仅工具清单比对会把候选版本误判为已发布，走查实测教训）。实测：**GUIDE×4 PUBLISHED、应用 ap-build-assistant PUBLISHED v4（cv=4）、8 工具 PUBLISHED** | `S2-处置后资产状态快照.txt` |
| S2 残留清理 | 删除 5：ap-probe-app-mxgetwq5/mxgf1ysr、ap-u12-skill-20261210-020045/020113、ap-probe-draft-mxgf1ysr；DISABLED 3：ap-demo-skill（被 execution_fact 证据 FK 钉住不可删——它曾作为连接测试探针目标，证据不可变属平台设计）、ap-probe-draft 与 ap-probe-draft-mxgetwq5（有发布史，DELETE 409 SKILL_STATE「只能删除从未发布的技能草稿」平台规则）；种子已移除 demo 登记步骤、探针目标重指 ap-list-apps | `S2-处置后资产状态快照.txt` |
| S6 webapp 入口 NOT_FOUND | 根因=直开 `15174/` 根路径无应用编码（App.vue 从路径取 code 得空串→网关 Routes 兜底「此入口不存在」）；**入口配方=`15174/<应用编码>`**（走查库可用：satellite-planning-assistant、user-governance-assistant）；加固=App.vue 空编码守卫（demo 放行），根路径给可行动中文指引 | `S6-入口带编码-satellite.png`、`S6-根路径守卫提示.png` |
| S5 助手问答 | 发布后 API 级 smoke **端到端通过**：会话创建 200（`s_3133f2507cc641549748b7407361dde0`，发布绑定生效）→ 模型正确路由 ap-list-apps（callId=78、tool/result 落账，验证重启后 skill-registry 真实执行与 vault 凭据解密）→ run `r_909e04f0329448bdaa9d4904984bb214` **SUCCEEDED**、`output.text`=工具结果汇总、usage={240 tk（10/230）}。注：初判「停滞」为口径错判——dev-hmac 下会话不写 assistant/message、turn/end 事件，回复以 run.output.text 为准（本目录 README 遗留 R4 口径），已按 R4 复核纠正；**面板多轮交互随负责人复走（原 S5 判据）** | 会话/运行 id 如上；R4 口径见 U12 证据 README 遗留节 |
| S3/S4 U11 两项 | 未验项属负责人补走（发布集成页选中报告后的图表/用例表/下载；ErrorBanner 吸顶录屏）——开发侧无代码改动 | — |
| 回归 | `App.vue` 改动后复跑：vue-tsc **0 错误**、vitest **739 例 738 过 1 既有豁免**（semantic-product-mounts 环境性）；种子 `node --check` 通过 | 本 README 口径+会话记录 |
| 运行栈 | skill-registry 已重建重启（四章节 jar，PID 见会话记录）对准走查库 u01_e2e；**engine-runtime 同步重建重启**（携带 U17-b 键名纠偏的 Tasks.java——走查重建点 6670d9d1 仍为首版错键 SQL，不重启则 T-U17 用量条恒 0）；其余四服务未触碰 | .local/logs |

## 遗留与口径

1. **ap-demo-skill/ap-probe-draft×2 不可硬删**：执行证据 FK 与发布史禁删均为平台不可变事实设计，以 DISABLED 终态登记；如需物理清除需专门的数据修复卡（不属本批）。
2. **engine 重建点说明**：走查记录「按新代码重建六服务」的时点在 U17-b（2f6b0067）之前，故 engine 带首版错键 SQL——本轮已重建纠正；T-U17 复走前无需其他环境动作。
3. 处置过程运行栈说明：走查栈 DB 实为 `agent_platform_u01_e2e`（.env 的 dev_v12 被启动环境覆盖）；重启 skill-registry/engine 时按实况对准 u01_e2e，避免双库脑裂。
