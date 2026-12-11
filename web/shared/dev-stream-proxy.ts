import type { ProxyOptions } from "vite";

// Vite 在收到上游响应后才监听下游关闭。首个心跳前切换会话时也要释放观察连接。
export function runtimeProxy(target: string): ProxyOptions {
  return {
    target,
    configure(proxy) {
      proxy.on("proxyReq", (upstream, request, downstream) => {
        if (request.method !== "GET" || !/\/events\/stream(?:\?|$)/.test(request.url ?? "")) return;
        const disconnect = () => upstream.destroy();
        if (downstream.destroyed) disconnect();
        else downstream.once("close", disconnect);
      });
    },
  };
}
