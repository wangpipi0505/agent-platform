# R-59 IAM 草稿调试入口

候选 D 打包前执行入口红灯。测试启动实际 Spring MVC 网关、受控门户票签发器和回环 HTTP 接收端。以指定应用、草稿修订、候选摘要和 STEP 模式请求 POST /admin/debug-runs，期望通过工作区校验后转发引擎。现有代码实际返回 403 SYS-AUTH-403。

~~~powershell
mvn -q -o -pl platform-gateway -am '-Dtest=GatewayPublishedRunProxyTest#draftDebugStartsOnlyAfterExactWorkspaceBuilderCheck' '-Dsurefire.failIfNoSpecifiedTests=false' test
~~~

退出 1。1 例执行，1 例断言失败，0 异常，0 跳过。
