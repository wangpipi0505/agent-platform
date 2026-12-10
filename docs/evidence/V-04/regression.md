# 前端回归

在 web 目录执行以下命令。首轮并行开发快照 756/761，三项尚在实现，一项审计用例超时。中途复跑 761/762。合入 SDK 后 763/764，vue-tsc 退出 0。唯一失败为 tests/semantic-product-mounts.test.ts:57 读取相邻 ontorepo 的 ReleaseHubView.vue 返回 ENOENT，同项已见 [U17 基线](../2026-12-09-U17/regression.txt)。未跳过、改弱断言或创建替代文件。

    node node_modules/vitest/vitest.mjs run --maxWorkers=3 --testTimeout=20000
    node node_modules/vue-tsc/bin/vue-tsc.js --noEmit

逐项对照 4d808f94 的 ENVIRONMENT、MODE、BINDING_STATUS、VERIFICATION_STATUS、EVENT 五张表，31 个原值和文案全部一致。三个 Vite 生产构建均成功，管理台与 webapp 有大分块提示。分别使用以下命令，输出到本地隔离目录。

    node node_modules/vite/bin/vite.js build --config <应用>/vite.config.ts --outDir <独立绝对路径>

应用依次为 admin、webapp、assistant.js。

[全量摘要](vitest-summary.txt)
