# V-05 本地登录限流与锁定｜2026-12-10

## 判据与证据

入口为 [LocalAuthentication](../../../platform-gateway/src/main/java/cn/agentplatform/gateway/api/LocalAuthentication.java)，计数与审计见 [LocalLoginLimiter](../../../platform-gateway/src/main/java/cn/agentplatform/gateway/api/LocalLoginLimiter.java)。下表对应 [LocalLoginLimitTest](../../../platform-gateway/src/test/java/cn/agentplatform/gateway/api/LocalLoginLimitTest.java) 中的 MockMvc 用例。使用真实 PBKDF2 校验、模拟 JDBC 返回行与成功出票，时钟可控。未部署或修改实际账号。

| 编号 | 操作 | 期望 | 证据 |
|---|---|---|---|
| V05-1 | 未知账号连续提交 6 次并变化转发头 | 前 4 次统一 401，后 2 次 429，查库 5 次。触发和拦截均有日志，无测试口令 | fifthFailureLocksEvenUnknownAccountsAndAuditsWithoutPassword |
| V05-2 | 第 5 次失败后 899999 毫秒输入正确口令，再过 1 毫秒重试。同时更换账号或来源 IP | 锁定期仍 429，拒绝不续期，到期可登录。其他键独立计数 | lockLastsFromFifthFailureAndDoesNotExtendOnBlockedAttempts |
| V05-3 | 让最早失败刚好满 15 分钟，保留其余 3 次，再错 2 次 | 先 401 后 429 | slidingWindowDropsOnlyExpiredFailures |
| V05-4 | 4 错后成功登录，再错 5 次 | 从头计数，第 5 次才锁定 | successfulLoginClearsEarlierFailures |
| V05-5 | 同键并发提交 12 次 | 4 个 401、8 个 429，只查库 5 次 | concurrentAttemptsCheckCredentialsAtMostFiveTimes |

## 运行边界

- 仅作用于网关本地登录。现有 SecurityConfiguration 已放行此入口，无需调整门户或其他路径。计数键使用与查库相同的去首尾空格用户名摘要和容器对端 IP。反向代理下若容器看到的是代理地址，同账号会共享该地址的计数。部署方需确保仅可信代理可影响地址解析。
- 仅凭据错误计数，参数错误、角色缺失和基础设施故障不计。沿用网关日志审计，锁定与后续拦截分别记录 LOCAL_LOGIN_LOCKED 和 LOCAL_LOGIN_BLOCKED，字段为用户名 SHA-256 摘要及 IP。未新增数据库审计表。
- 单实例使用单调时钟，重启清零，多副本之间不共享。256 个分桶分别串行验密，桶内按最后失败时间惰性回收。每桶最多保存 1024 个键，满时该桶新键暂返 429 并记 LOCAL_LOGIN_CAPACITY，防止随机账号耗尽内存或挤掉已有锁定。

## 验证

在工作树根目录使用 JDK 21、Maven 3.9.16 和本机离线缓存。初次定向红测确认旧实现第 5 次仍为 401。完整回归摘要见 [验证摘录](verification.txt)。

```powershell
mvn.cmd -o "-Dmaven.repo.local=$HOME/.m2" -pl platform-gateway -am test "-Dtest=LocalLoginLimitTest,LocalAuthenticationTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn.cmd -o "-Dmaven.repo.local=$HOME/.m2" -pl platform-gateway -am test
```

最终登录定向 7 项通过。公共模块 413 项中 4 个断言失败、1 个错误，阻断默认 reactor。使用 4d808f94 原始源码快照单独重跑 AuthorityPolicyTest、LocalRunAdvanceAuthorityTest、ServiceTokensDeploymentModeTest，复现相同 4 个失败、1 个错误。网关另按全部测试类名执行，环境缺少若干历史 .local 联调输入。模块整体未通过，不能据定向测试宣称全绿。

[现场验证](live.txt)记录了真实网关的 401、429 和审计事件。网关按全部测试类另跑 318 项，首轮 6 失败、47 错误。其中本卡捕获控制台日志的断言受套件日志上下文影响，已改为直接捕获 Logback 事件，随后登录定向 7 项通过。其余失败涉及历史联调输入、应用上下文和 TLS 等。独立基线快照缺失更多环境资料，无法据此证明全套零新增。未将局部重跑折算成全套通过。
最终网关包再次实测随机未登记账号连续提交 6 次，前四次 401，随后两次 429。

## 补充复核

- 登录和网关 IAM、门户降级组合回归 45/45。命令在前述定向命令中改用 `-Dtest=GatewayIamPortalHttpTest,LocalLoginLimitTest,LocalAuthenticationTest,PortalSessionDegradeTest`，见验证摘录。

[逐方法比对](method-comparison.json)使用 Surefire XML 的 classname 和 name。当前 XML 包含修复后的定向重跑，剩余 52 个失败方法均在 4d808f94 独立快照的 186 个失败方法内。48 个异常类型一致，4 个不同。基线由 git archive 导出各模块源码、资源、POM 与 contracts，不含未跟踪的 .local 环境资料。两端均通过枚举 platform-gateway/src/test 下全部 *Test.java 的类名传给 Maven -Dtest 执行，保留 -am 与 -Dsurefire.failIfNoSpecifiedTests=false。结果只能说明没有新增失败方法名，不能证明失败原因相同。
