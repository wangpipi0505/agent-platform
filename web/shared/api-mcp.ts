/**
 * M5-2：MCP 连接域真实 API 客户端（经网关）——F3-3 资产页·MCP 连接数据面。
 *
 * 端点（skill-registry McpConnectionController，A3-6 七条，网关/authority 已登记）：
 *   POST /admin/mcp-connections                 登记
 *   PUT  /admin/mcp-connections/{id}            配置变更（revision+1）
 *   GET  /admin/mcp-connections/{id}            单条
 *   POST /admin/mcp-connections/{id}/test       连通测试（失败带类别）
 *   POST /admin/mcp-connections/{id}/discover   触发发现（批次串行）
 *   GET  /admin/mcp-connections/{id}/tools?diff 目录快照/差异
 *   POST /admin/mcp-connections/{id}/tools/review  审核生成技能草稿
 *
 * 诚实边界：服务端无 GET 列表端点（仅按 id 读取）——列表以本地已知 id 索引（localStorage）
 * 逐条 GET 聚合，均为服务端真实行；索引不含的连接（他端创建）不出现，如实登记。
 */
import { useApi } from "./api";
import { guard, type ApiFailure } from "./api-task";

export type { ApiFailure };

export type McpTransport = "STREAMABLE_HTTP" | "SSE_LEGACY";
export type McpStatus = "DRAFT" | "ACTIVE" | "DISABLED";
export type McpFailureCategory = "AUTH_FAILED" | "TIMEOUT" | "PROTOCOL_ERROR" | "UNREACHABLE";
export type McpToolChangeType = "ADDED" | "CHANGED" | "REMOVED";

export interface McpTool {
  toolName: string;
  schemaDigest: string;
  skillDraftRef?: string;
  changeType?: McpToolChangeType;
  [key: string]: unknown;
}
export interface McpConnection {
  id: string;
  name: string;
  endpoint: string;
  transport: McpTransport;
  revision: number;
  endpointProfileRef?: string | null;
  timeoutMs?: number;
  status?: McpStatus;
  lastTest?: Record<string, unknown> | null;
  lastDiscovery?: { status: string; category?: string; batchNo: number } | null;
  catalogBatchNo?: number | null;
  tools?: McpTool[];
  [key: string]: unknown;
}

const KNOWN_IDS_KEY = "ap-mcp-known-ids";

function readKnownIds(): string[] {
  try {
    const raw = localStorage.getItem(KNOWN_IDS_KEY);
    const parsed = raw ? JSON.parse(raw) : [];
    return Array.isArray(parsed) ? parsed.map(String).filter(Boolean) : [];
  } catch {
    return [];
  }
}
function writeKnownIds(ids: string[]) {
  try {
    localStorage.setItem(KNOWN_IDS_KEY, JSON.stringify([...new Set(ids)]));
  } catch {
    /* 隐私模式忽略 */
  }
}
function rememberId(id: string) {
  if (id) writeKnownIds([...readKnownIds(), id]);
}

function normalizeConnection(row: any): McpConnection {
  return {
    ...(row ?? {}),
    id: String(row?.id ?? row?.connectionId ?? row?.connection_id ?? row?.code ?? ""),
    name: String(row?.name ?? ""),
    endpoint: String(row?.endpoint ?? row?.base_endpoint ?? row?.baseEndpoint ?? ""),
    transport: (row?.transport ?? "STREAMABLE_HTTP") as McpTransport,
    revision: Number(row?.revision ?? 0),
    status: (row?.status ?? "DRAFT") as McpStatus,
    lastTest: row?.lastTestResult ?? row?.lastTest ?? row?.last_test ?? null,
  };
}

interface McpConnectionInput {
  name: string;
  transport: McpTransport;
  endpoint?: string;
  endpointProfileRef?: string;
  secretRef?: string;
  timeoutMs: number;
  status?: McpStatus;
}

function config(input: McpConnectionInput) {
  const { endpoint, endpointProfileRef, ...rest } = input;
  return { ...rest, ...(endpointProfileRef ? { endpointProfileRef } : { baseEndpoint: endpoint }) };
}

/** 连接列表（真实端点聚合）：本地已知 id 逐条 GET；404 的 id 从索引剔除（如如实降级）。 */
export async function listMcpConnections(): Promise<McpConnection[]> {
  const api = useApi();
  const ids = readKnownIds();
  const rows = await Promise.all(
    ids.map(async (id) => {
      try {
        return normalizeConnection(await api<any>(`/admin/mcp-connections/${encodeURIComponent(id)}`));
      } catch (e: any) {
        if (e?.status === 404) return null;
        throw e;
      }
    }),
  );
  const found = rows.filter((row): row is McpConnection => row !== null);
  writeKnownIds(found.map((row) => row.id));
  return found;
}

/** 单条（真实端点）。 */
export async function getMcpConnection(id: string): Promise<McpConnection | ApiFailure> {
  const api = useApi();
  return guard(async () => normalizeConnection(await api<any>(`/admin/mcp-connections/${encodeURIComponent(id)}`)));
}

/** 登记（真实端点）：新 id 记入本地索引（列表可见）；transport/code/baseEndpoint/timeoutMs 由页面
 *  表单值映射派生（服务端字段对：endpointProfileRef 与 baseEndpoint 二选一；timeoutMs 必填正整数）。 */
export async function createMcpConnection(req: McpConnectionInput & { code: string }) {
  const api = useApi();
  return guard(async () => {
    const row = normalizeConnection(
      await api<any>("/admin/mcp-connections", "POST", { ...config(req), requestId: crypto.randomUUID() }),
    );
    rememberId(row.id);
    return row;
  });
}

/** 配置变更（真实端点）：端点/凭据/传输任一变更 revision+1。 */
export async function updateMcpConnection(
  id: string,
  req: McpConnectionInput & { expectedRevision: number },
) {
  const api = useApi();
  return guard(async () => normalizeConnection(await api<any>(`/admin/mcp-connections/${encodeURIComponent(id)}`, "PUT", { ...config(req), requestId: crypto.randomUUID() })));
}

/** Test the currently registered connection revision. */
export async function testMcpConnection(id: string) {
  const api = useApi();
  return guard(async () => api<any>(`/admin/mcp-connections/${encodeURIComponent(id)}/test`, "POST", { requestId: crypto.randomUUID() }));
}

/** 触发发现（真实端点）：批次串行（batch_no）。 */
export async function discoverMcpTools(id: string) {
  const api = useApi();
  return guard(async () => api<any>(`/admin/mcp-connections/${encodeURIComponent(id)}/discover`, "POST", { requestId: crypto.randomUUID() }));
}

/** 目录快照/差异（真实端点）：diff=true 返回 ADDED/CHANGED/REMOVED。 */
export async function listMcpTools(id: string, query: { diff?: boolean } = {}) {
  const api = useApi();
  return guard(async () =>
    api<any>(`/admin/mcp-connections/${encodeURIComponent(id)}/tools?diff=${query.diff ? "true" : "false"}`),
  );
}

/** 审核生成技能草稿（真实端点）：skillDraftRef。 */
export async function reviewMcpTools(id: string, req: { toolName: string; revision: number; batchNo: number; schemaDigest: string }) {
  const api = useApi();
  return guard(async () =>
    api<any>(`/admin/mcp-connections/${encodeURIComponent(id)}/tools/review`, "POST", { ...req, requestId: crypto.randomUUID() }),
  );
}
