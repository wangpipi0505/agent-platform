# U12 入口可见性取证说明

- 截图 `entry-visible-admin.png`：管理台（dev 登录，developer-v12 = ADMIN/EDITOR/APPROVER）右下角「构建助手」悬浮按钮渲染；点击打开对话面板。
- 截图 `panel-dialog-toolcall.png`：面板内提问「平台现在有哪些应用」→ 调用 ap-list-apps → 回复 + 工具调用标注（ap-list-apps）。
- USER/OPERATOR 不可见：可见性纯函数 `assistantEntryVisible`（web/admin/src/build-assistant.ts）单测断言 USER/OPERATOR/APPROVER = false（web/tests/build-assistant.test.ts，6/6 通过）；
  页面内同源逻辑执行结果：admin=true, builder=true, user=false, operator=false, approver=false（本说明同目录浏览器执行留痕）。
- 服务端对应复核：应用 guard.roles=["BUILDER"]（ADMIN 通配）——USER 主体轮次受理 403（runs/u12-05-user-turn.json）。
