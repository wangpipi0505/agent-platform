/**
 * M5-2：插件域真实 API 客户端（经网关）——F3-3 资产页·插件与来源数据面。
 *
 * 端点（skill-registry PluginGovernanceController，A3-5，网关/authority 已登记）：
 *   GET/POST /admin/plugin-sources                     来源目录/登记
 *   POST     /admin/plugin-sources/{id}/discover       触发发现（202 {discoveryId,status}）
 *   GET      /admin/plugin-sources/{id}/discoveries/{discoveryId}  发现批次轮询
 *   GET      /admin/plugins                            插件目录（status/source 过滤）
 *   POST     /admin/plugins/{versionId}/enable|disable 启停（disable 必填 reason）
 *   POST     /admin/plugins/{versionId}/grants         授权登记
 *   DELETE   /admin/plugins/grants/{grantId}           授权撤销
 */
import { useApi } from "./api";
import { guard } from "./api-task";

export type PluginSourceStatus = "ACTIVE" | "DISABLED";
export type PluginStatus = "DISCOVERED" | "ENABLED" | "DISABLED" | "REVOKED";
export type DiscoveryStatus = "QUEUED" | "RUNNING" | "SUCCEEDED" | "FAILED";

export interface MockPluginSource {
  /** id=sourceId 别名（页面消费面保持 mock 形状）。 */
  id: string;
  sourceId: string;
  name: string;
  type: string;
  url: string;
  status: PluginSourceStatus;
  lastDiscoveryAt?: string | null;
  lastDiscoveryId?: string | null;
  [key: string]: unknown;
}
export interface PluginGrant {
  grantId: string;
  granteeType: string;
  granteeCode: string;
  capabilities: string[];
  status: string;
  [key: string]: unknown;
}
export interface MockPlugin {
  versionId: string;
  pluginId?: string;
  name: string;
  version: string | number;
  sourceId?: string;
  status: PluginStatus;
  grants: PluginGrant[];
  capabilities: string[];
  manifestDigest?: string;
  confirmationDiscoveryId?: string;
  [key: string]: unknown;
}
export interface MockDiscovery {
  discoveryId: string;
  sourceId: string;
  status: DiscoveryStatus;
  changes?: { added: PluginChange[]; changed: PluginChange[]; removed: PluginChange[] };
  /** 失败原因（{code,message} 形状；服务端原始字符串如实包装为 DISCOVERY_FAILED）。 */
  error?: { code: string; message: string };
  [key: string]: unknown;
}

interface PluginChange {
  plugin: string;
  version: string;
  previousVersion?: string;
  versionId: string | number;
  capabilities: unknown[];
}

const asArray = (value: any): any[] => (Array.isArray(value) ? value : Array.isArray(value?.items) ? value.items : []);
const capabilityNames = (values: unknown) => asArray(values).map((capability) =>
  typeof capability === "string" ? capability : `${capability.type}:${capability.ref}`,
);

function normalizeGrant(row: any): PluginGrant {
  return {
    ...row,
    grantId: String(row?.grantId ?? row?.id ?? ""),
    granteeType: String(row?.granteeType ?? ""),
    granteeCode: String(row?.granteeCode ?? ""),
    capabilities: capabilityNames(row?.capabilities),
    status: String(row?.status ?? ""),
  };
}

function normalizeSource(row: any): MockPluginSource {
  const sourceId = String(row?.sourceId ?? row?.source_id ?? row?.id ?? "");
  return {
    ...(row ?? {}),
    id: sourceId,
    sourceId,
    name: String(row?.name ?? ""),
    type: String(row?.sourceType ?? row?.type ?? ""),
    url: String(row?.location ?? row?.url ?? ""),
    status: (row?.status ?? "ACTIVE") as PluginSourceStatus,
    lastDiscoveryAt: row?.lastDiscoveredAt ?? row?.lastDiscoveryAt ?? null,
    lastDiscoveryId: row?.lastDiscoveryId ?? row?.last_discovery_id ?? null,
  };
}

function normalizePlugin(row: any): MockPlugin {
  return {
    ...(row ?? {}),
    versionId: String(row?.versionId ?? row?.version_id ?? row?.id ?? ""),
    pluginId: row?.pluginId ?? row?.plugin_id,
    name: String(row?.name ?? row?.pluginName ?? ""),
    version: row?.version ?? row?.versionNo ?? "",
    sourceId: String(row?.sourceId ?? row?.source_id ?? ""),
    status: (row?.status ?? "DISABLED") as PluginStatus,
    grants: asArray(row?.grants).map(normalizeGrant),
    capabilities: capabilityNames(row?.capabilities),
  };
}

/** 来源目录（真实端点）。 */
export async function listPluginSources(): Promise<MockPluginSource[]> {
  const api = useApi();
  return asArray(await api<any>("/admin/plugin-sources")).map(normalizeSource);
}

/** 登记来源（真实端点）。 */
export async function createPluginSource(req: { code: string; name: string; type: string; url: string; secretRef?: string }) {
  const api = useApi();
  return guard(async () => normalizeSource(await api<any>("/admin/plugin-sources", "POST", {
    requestId: crypto.randomUUID(), code: req.code, name: req.name, sourceType: req.type, location: req.url,
    ...(req.type === "REGISTRY" && req.secretRef ? { secretRef: req.secretRef } : {}),
  })));
}

export async function setPluginSourceEnabled(sourceId: string, enabled: boolean, reason?: string) {
  const api = useApi();
  return guard(async () => normalizeSource(await api<any>(
    `/admin/plugin-sources/${encodeURIComponent(sourceId)}/${enabled ? "enable" : "disable"}`, "POST",
    { requestId: crypto.randomUUID(), ...(enabled ? {} : { reason }) },
  )));
}

/** 触发发现（真实端点）：202 {discoveryId,status:'QUEUED'} → 轮询。 */
export async function triggerDiscovery(sourceId: string) {
  const api = useApi();
  return guard(async () => {
    const done = await api<any>(`/admin/plugin-sources/${encodeURIComponent(sourceId)}/discover`, "POST", {
      requestId: crypto.randomUUID(),
    });
    return {
      discoveryId: String(done?.discoveryId ?? done?.discovery_id ?? ""),
      status: (done?.status ?? "QUEUED") as DiscoveryStatus,
      batchNo: Number(done?.batchNo),
    };
  });
}

/** 发现批次轮询（真实端点）：QUEUED/RUNNING/SUCCEEDED/FAILED；失败保留上一次成功目录。 */
export async function pollDiscovery(sourceId: string, discoveryId: string) {
  const api = useApi();
  return guard(async () => {
    const done = await api<any>(
      `/admin/plugin-sources/${encodeURIComponent(sourceId)}/discoveries/${encodeURIComponent(discoveryId)}`,
    );
    const changes = done?.changes ?? {};
    const rawError = done?.error ?? done?.errorMessage;
    const errorShape =
      rawError && typeof rawError === "object"
        ? { code: String(rawError.code ?? "DISCOVERY_FAILED"), message: String(rawError.message ?? "") }
        : rawError
          ? { code: "DISCOVERY_FAILED", message: String(rawError) }
          : undefined;
    const view: MockDiscovery & Record<string, unknown> = {
      ...(done ?? {}),
      discoveryId: String(done?.discoveryId ?? discoveryId),
      sourceId: String(done?.sourceId ?? sourceId),
      status: (done?.status ?? "RUNNING") as DiscoveryStatus,
      changes: {
        added: asArray(changes.added),
        changed: asArray(changes.changed),
        removed: asArray(changes.removed),
      },
      error: errorShape,
    };
    return view;
  });
}

/** 插件目录（真实端点）：status/source 过滤。 */
export async function listPlugins(
  query: { status?: PluginStatus; source?: string; appCode?: string } = {},
): Promise<MockPlugin[]> {
  const api = useApi();
  const params = new URLSearchParams();
  if (query.status) params.set("status", query.status);
  if (query.source) params.set("source", query.source);
  if (query.appCode) params.set("appCode", query.appCode);
  const rows = await api<any>(`/admin/plugins?${params.toString()}`);
  return asArray(rows).map(normalizePlugin);
}

/** 启停（真实端点）：disable 必填 reason。 */
export async function setPluginEnabled(
  versionId: string, enabled: boolean, reason?: string,
  confirmation?: { discoveryId: string; manifestDigest: string },
) {
  const api = useApi();
  return guard(async () =>
    api<any>(`/admin/plugins/${encodeURIComponent(versionId)}/${enabled ? "enable" : "disable"}`, "POST", {
      requestId: crypto.randomUUID(), ...(enabled ? confirmation : { reason }),
    }),
  );
}

export async function listPluginGrants(versionId: string, appCode?: string, page = 1) {
  const api = useApi();
  const params = new URLSearchParams({ page: String(page), pageSize: "20" });
  if (appCode) params.set("appCode", appCode);
  return guard(async () => {
    const data = await api<any>(`/admin/plugins/${encodeURIComponent(versionId)}/grants?${params}`);
    return { items: asArray(data).map(normalizeGrant), total: Number(data?.total ?? 0) };
  });
}

/** 授权登记（真实端点）：返回授权后的插件行（重新读取目录中该版本）。 */
export async function addPluginGrant(
  versionId: string,
  req: { granteeType: string; granteeCode: string; [key: string]: unknown },
) {
  const api = useApi();
  return guard(async () => normalizeGrant(await api<any>(`/admin/plugins/${encodeURIComponent(versionId)}/grants`,
    "POST", { ...req, requestId: crypto.randomUUID() })));
}

/** 授权撤销（真实端点）。 */
export async function removePluginGrant(grantId: string) {
  const api = useApi();
  return guard(async () => {
    await api<any>(`/admin/plugins/grants/${encodeURIComponent(grantId)}`, "DELETE", { requestId: crypto.randomUUID() });
    return { grantId, revoked: true as const };
  });
}
