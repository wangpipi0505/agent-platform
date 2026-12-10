# U18 统一登录门户兜底——证据索引（2026-12-10，台账 v1.214/记录 171）

负责人指示（2026-12-10）：统一用户系统是统一用户系统，门户是入口不是唯一入口——门户没给身份就应跳转本软件自己的登录页；不存用户口令，凭据走门户接口校验；门户不可用走数据库映射兜底；"全局参数一条路憋死"作废。

## 交付

| 层 | 内容 | 文件 |
| --- | --- | --- |
| 网关端点 | `POST /auth/login`（permitAll）：PBKDF2WithHmacSHA256(120k/256bit) 常时比较 `gateway.account_mapping`（LOCAL=本机兜底凭据/PORTAL=仅身份映射），签发平台 JWT（同 dev-token 信封）；失败统一 401 防枚举；尝试落审计（不含口令） | `platform-gateway/.../LocalAuthentication.java` + `db/migration/V1__account_mapping.sql`（行不可删触发器）+ pom（starter-jdbc/flyway-core/flyway-database-postgresql——网关首次接入 DB/Flyway） |
| 白名单 | `/auth/login` 加入 SecurityConfiguration permitAll（与 dev-token 同列；iam 态 dev-token 404 门不受影响） | `admin-common/.../SecurityConfiguration.java` L256 |
| 前端 | portal 模式 + 无门户桥接 → 渲染本机登录表单（不再死路）；BrowserLogin（HTTPS 浏览器登录）配置时仍优先；`loginPassword` 会话方法（复用 devIdentity/install） | `web/shared/portal-auth.ts`、`web/admin/src/LocalLogin.vue`、`web/admin/src/PortalShell.vue` |
| 种子 | `scripts/seed-account-mapping.mjs`（PBKDF2 同参，ON CONFLICT 更新；PGCLIENTENCODING=GBK 解中文参数） | scripts/ |

## 实测（走查栈，18080 网关 u01_e2e）

1. `POST /auth/login` admin/U18-fallback-2026 → **200** accessToken（sub=admin-fallback, roles=[EDITOR,ADMIN,APPROVER], tenant=local-v12）；错口令 → **401**（ACCOUNT 语义统一信封）。
2. 网关单测 `LocalAuthenticationTest` 2/2：JS/Java 跨语言向量（node pbkdf2Sync ↔ Java SecretKeyFactory 逐字节一致）+ 畸形输入 fail-closed。
3. **portal 模式端到端**（独立 vite 15193，VITE_AUTH_MODE=portal）：直开浏览器 → 登录表单出现（旧"请从门户打开工作台"死路文案移除）→ 表单登录 → **完整工作台渲染**（顶栏 admin-fallback+退出、智能体管理真实数据、全套菜单）→ 截图 `U18-本机登录表单.png`。
4. 统一用户系统接口验权：iam 模式既有 authority.* 链路承载（本端点在其不可用时保证"一条路不憋死"）；PORTAL 类映射行（仅身份映射）为接口验权后的角色落点预留。

## 口径与遗留

1. 凭据接口验权（门户可达路径）= 既有 iam 模式职责；本卡交付"无门户身份→本机登录页+数据库映射兜底"完整可用。
2. 登录失败不区分账号不存在/口令错（防枚举）；尝试限流/锁定未含（登记后续）。
3. 网关首接 Flyway：依赖三件（starter-jdbc/flyway-core/flyway-database-postgresql）与兄弟服务同源，V1 迁移建 gateway schema。
