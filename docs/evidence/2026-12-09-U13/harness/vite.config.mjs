import { defineConfig } from "vite";
import { fileURLToPath } from "node:url";

// U13 取证专用临时 dev server（复制到 web/.u13-tmp/ 使用）：静态托管新旧两个
// assistant.js 构建产物，并以 /@fs 直连真实 TS 源（线 B canvas 提色链路）。
export default defineConfig({
  root: fileURLToPath(new URL(".", import.meta.url)),
  server: {
    port: 25199,
    strictPort: true,
    host: "127.0.0.1",
    watch: { ignored: ["**/.chrome-profile/**", "**/shots/**"] },
    fs: { allow: [fileURLToPath(new URL("../", import.meta.url))] },
  },
});
