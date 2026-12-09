# U13 浏览器实测 harness 复现说明

> 证据采集时本目录四个文件被复制到临时目录 `web/.u13-tmp/` 执行（不进库），
> 采集完成后临时目录已删除；本目录为归档副本，可按以下步骤完整复现。

## 复现步骤

```bash
cd <repo>/agent-platform/web

# 1) 两个 bundle：
#    old-assistant.js = HEAD 基线（不含本卡改动），new-assistant.js = 本卡构建产物
mkdir -p .u13-tmp/baseline
git archive HEAD web contracts | tar -x -C .u13-tmp/baseline
node node_modules/vite/bin/vite.js build \
  --config .u13-tmp/baseline/web/assistant.js/vite.config.ts \
  --outDir ../../old   # （或进入该目录单独 build 后拷出为 old-assistant.js）
npx vite build --config assistant.js/vite.config.ts
cp assistant.js/dist/assistant.js .u13-tmp/new-assistant.js
cp <基线构建产物> .u13-tmp/old-assistant.js

# 2) harness 四件套拷入 .u13-tmp/：compat.html theme.html extract.html
#    vite.config.mjs collect.mjs（collect.mjs 里证据输出路径按实际调整）

# 3) 起 dev server（端口 25199，fs.allow 覆盖 web/ 源码目录）
cd .u13-tmp && node ../node_modules/vite/bin/vite.js --config vite.config.mjs

# 4) 采集（Chrome + Playwright，逐状态截图/console 捕获/页内像素 diff）
node collect.mjs
```

## 页面与判据对应

| 页面 | 判据 |
| --- | --- |
| `compat.html?bundle=old\|new` | U13-01 向后兼容（不传 theme 五处目检 + 页内 canvas 像素 diff <0.1%） |
| `theme.html?case=full\|light\|guard` | U13-02 线 A 九项参数即时换肤 / U13-04 对比度护栏（#777+白字） |
| `extract.html` | U13-03 线 B 提色（canvas 合成 GSA 风格图/纯白底回退/绿色系）+ 片段生成 |
| `snippet-host.html`（collect 生成） | U13-02 复制的 init 片段独立宿主复制即用 |

## 注意

- SDK IIFE 全局名是 `window.AIAssistant`（vite lib `name: "AIAssistant"`）。
- 端口 25181 等常被其他 dev/preview 进程占用，且会以 SPA fallback 返回 200 造成假可用，务必用 `strictPort` + 内容断言。
- Chrome profile 放 `os.tmpdir()`，勿放被 vite watch 的目录（Windows 下文件锁会击穿 watcher）。
