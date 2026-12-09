# U07 证据索引（SchemaForm 与 Wizard 组件——五处 JSON 表单化）

- 基线：分支 `feat/u-batch-20261209` @ `e3b60bbb`（实测：2026-12-09 @ e3b60bbb，工作区 clean）
- 实现锚点：
  - 新组件：`web/shared/components/SchemaForm.vue`（模式编排/源码切换/ajv 2020 校验/双向同步）、`web/shared/components/SchemaFields.vue`（数据模式递归字段）、`web/shared/components/SchemaNodeEditor.vue`（Schema 编辑模式递归）、`web/shared/components/CodeEditor.vue`（可编辑 CodeMirror + selectLine 错误行定位）、`web/shared/components/Wizard.vue`（el-steps + drafts.ts 草稿含步骤位置 + 恢复/放弃显式入口）
  - 纯函数层：`web/shared/schema-form-json.ts`（方言归一 type 数组/nullable、默认值脚手架、JSON.parse 报文与 ajv JSON Pointer → 源码行号定位、ajv 错误中文映射）
  - 替换①：`web/admin/src/SkillWizard.vue` 重构为 Wizard+SchemaForm（6 步 ≤8；输入/输出 Schema 与 process 契约走「Schema 编辑模式」，守卫属性走数据模式动态键行；末步检查注册=分组只读摘要 CodeViewer；保留 SkillBusinessFields 子组件与 submit 失败回跳）；`web/admin/src/pages/SkillsPage.vue` 挂载弹层 `min(760px,96vw)`→`min(1080px,96vw)`（≥960px 独立层）
  - 替换②：`web/admin/src/ChatConfig.vue`「完整配置编辑」→ SchemaForm（`web/admin/src/chat-config-schema.ts` 平台方言 config 契约；「源码」模式保留）
  - 替换③：`web/admin/src/EvaluationInputs.vue` 手工用例数组 → 用例行编辑表（inputs 结构化键值行 / safety 开关 / expected+assertion 复用 `shared/AssertionEditor.vue`；EXACT 缺省省略 assertion 字段与既有 API 载荷一致）

## 逐判据证据

| 编号 | 复现命令 | 原始输出文件 | 结论 |
| --- | --- | --- | --- |
| U07-01 裸 JSON 清零 | `grep -rnE 'type="textarea"' web/admin/src/SkillWizard.vue web/admin/src/ChatConfig.vue web/admin/src/EvaluationInputs.vue \| grep -iE 'JSON\|Schema\|契约\|数组\|attributes\|用例'`（0 命中）；全 web 残留扫描见 B 段（按行内容匹配，剥离文件名前缀） | `U07-01-grep.txt` | 卡面五处（SkillWizard 输入/输出 Schema、process 契约、守卫属性、ChatConfig 完整配置、EvaluationInputs 用例数组）JSON textarea **全部清零**；SkillWizard 残留 `<pre>` 0 个（末步改分组只读摘要 CodeViewer）；全 web 残留均为卡面五处之外归口（integration 域禁改区/能力包域/调试域/文档导入器/引导域/运行域），见文件 C 段归口说明 |
| U07-02 SchemaForm 六维契约覆盖 | `cd web && npx vitest run tests/schema-form.test.ts` | `U07-02-03-schema-form.txt` | 9/9 通过。「类型/枚举/必填/嵌套/数组/文件六类字段全部表单化：控件逐一驱动后生成 JSON 与手写样例等价」用 GSA 技能契约风格样例（string+maxLength、enum、integer+范围、boolean、嵌套 object+required、array 行编辑、format:binary artifactId）经真实组件树逐控件驱动，`toEqual(HANDWRITTEN)` 相等断言通过；方言归一（type 数组含 null / nullable:true）与透传键不丢失各有专项断言 |
| U07-03 源码双向同步 | 同上（`tests/schema-form.test.ts` 源码模式 4 例） | `U07-02-03-schema-form.txt` | 表单改→源码刷新；非法 JSON→错误就地显示（data-test=schema-form-source-error）+行号定位且不污染表单（modelValue 断言不变）；修正后表单重建；源码合法但违反 Schema 报首条可定位 ajv 错误不回写；Schema 编辑模式根非对象拒绝 |
| U07-04 向导草稿恢复 | `cd web && npx vitest run tests/wizard-draft.test.ts` | `U07-04-wizard-draft.txt` | 4/4 通过。值与步骤变化自动写入 localStorage（复用 shared/drafts.ts，含步骤位置）；刷新后恢复条出现→「恢复草稿」回原步骤且数据完整（emit restore payload 断言）；「放弃草稿」显式入口清空存储；空向导不误报恢复 |
| U07-05 回归零新增失败 | `cd web && npx vitest run`；`cd web && npx vue-tsc --noEmit` | `U07-05-regression.txt` | vitest **674 passed / 1 failed（675 总数）**，对照改动前基线 660/1（661 总数）：新增 14 例全部通过（schema-form 9 + wizard-draft 4 + process-registration 净增 1），唯一失败仍为既有环境性失败 `semantic-product-mounts.test.ts`（ENOENT 外部 ontorepo 路径，基线同败，按编码与交付规范 §3 豁免），**零新增失败**；vue-tsc **0 error**；SkillWizard 既有测试适配后全绿（process-registration 5 + mcp-registration 25 + resource-workbench 含 wizard 源码锚点） |

## 回归报告

- `U07-05-regression.txt`：全量 vitest、vue-tsc、planning-ui/configuration-pages/onboarding-session/app-chat-tools 四个定向 .check 配置输出。
- `.check` 说明：`planning-ui.check.ts` 2 例中 1 例（对话页 DOMPurify node 环境缺 DOM）**HEAD 既有失败**，已用 `git stash push -u` 对照 HEAD 复跑确认与 U07 无关；ChatConfig 相关用例（配置页选择本体并保存）通过。其余三个 .check 配置全绿。

## 遗留与豁免声明

1. **全 web 裸 JSON 残留归口（非本卡五处、按卡面范围未动）**：integration 域四个面板（本卡禁改区，其他泳道在途）；CapabilityPackagesPage 能力包声明/绑定 JSON（能力包域交付物，不在卡面五处清单）；debug-panel/NamedInputs 与 shared/SchemaInputs（调试域）；OpenApiImport 文档粘贴框（导入器）；onboarding/GoalCriteriaStep 回退输入（引导域 U04）；workspace/AppRunPanel 运行调试高级输入（运行域）。如需清零可另开卡按域治理。
2. SchemaForm 数据模式中「透传键」（Schema 未声明的既有键）以动态键行呈现并可编辑/删除，保存不丢数据——这是对 ChatConfig 完整配置（含服务端管理字段）的兼容设计，替换前后载荷逐字段一致。
3. Wizard 草稿键 `skill-register` 为创建向导专用（SkillsPage 单一入口）；draftRev 固定 1（无服务端修订语义）。
4. CodeMirror 源码编辑器无 JSON 语法高亮包（依赖仅有 codemirror 6 basicSetup，未新增依赖），错误定位通过 selectLine 选中文本行实现（CodeEditor.vue expose），不影响校验与同步功能。
5. 组件测试加载器（schema-form.test.ts）自行编译 SFC script+template（compileScript+compileTemplate），与 @vitejs/plugin-vue 同语义；element-plus 以未解析元素渲染、codemirror 以行为桩替换——仅测试环境，生产构建不受影响。
