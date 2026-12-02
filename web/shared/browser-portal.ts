import type { PortalTokenProvider } from "./portal-auth";

const path = "/auth/browser/";
const headers = { "X-Agent-Portal": "1" };

export interface BrowserChallenge {
  enabled: boolean;
  challengeId?: string;
  image?: string;
}

async function request(action: string, body?: object): Promise<Response> {
  const response = await fetch(path + action, {
    method: body === undefined ? "GET" : "POST",
    credentials: "same-origin",
    cache: "no-store",
    headers: body === undefined ? headers : { ...headers, "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (response.ok) return response;
  const result = await response.json().catch(() => ({}));
  const fallback = response.status === 429 ? "登录请求过于频繁，请稍后重试" : "登录服务暂不可用，请稍后重试";
  throw Object.assign(new Error(result.message || fallback), { status: response.status });
}

export function browserSecureUrl(current: string, port: string): URL | undefined {
  if (!/^[1-9]\d{0,4}$/.test(port) || Number(port) > 65535) return;
  const target = new URL(current);
  if (target.protocol !== "http:") return;
  target.protocol = "https:";
  target.port = port;
  return target;
}

export function browserPortalEnabled(port: string | undefined): boolean {
  return !!port && location.protocol === "https:";
}

export const browserPortal: PortalTokenProvider = {
  async getAccessToken() {
    const response = await request("session");
    return (await response.json()).accessToken;
  },
  onSessionChanged() { return () => {}; },
};

export async function getBrowserChallenge(): Promise<BrowserChallenge> {
  return (await request("captcha")).json();
}

export async function loginBrowser(username: string, password: string, code: string, challengeId?: string) {
  await request("login", { username, password, code, challengeId });
}

export async function logoutBrowser() {
  await request("logout", {});
}
