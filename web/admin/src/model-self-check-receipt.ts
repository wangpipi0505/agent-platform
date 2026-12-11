type Login = { generation:number; user?:{tenantId:string; principalId:string} };
type Check = { checkedAt:string; status:string; reason:string };
type Store = {generation:number; tenantId:string; principalId:string; entries:Map<string,Check>};
const receipts = new WeakMap<Login,Store>();

function activeStore(auth: Login) {
  const store = receipts.get(auth);
  return store && store.generation === auth.generation && store.tenantId === auth.user?.tenantId && store.principalId === auth.user?.principalId ? store : undefined;
}
export function readSelfCheck(auth: Login, entryId: unknown) {
  return activeStore(auth)?.entries.get(String(entryId));
}
export function checkReason(raw: {reason?:unknown; checks?:unknown}) {
  if (typeof raw.reason === "string" && raw.reason) return raw.reason;
  return Array.isArray(raw.checks) ? raw.checks.filter(check => ["FAIL","WARN"].includes(check?.status) && typeof check.message === "string")
    .map(check => check.message).join("；") : "";
}
export function rememberSelfCheck(auth: Login, entryId: unknown, raw: Record<string,unknown>) {
  if (!auth.user?.tenantId || !auth.user.principalId || !raw || String(raw.entryId) !== String(entryId) ||
      typeof raw.checkedAt !== "string" || !Number.isFinite(Date.parse(raw.checkedAt)) ||
      !["HEALTHY","DEGRADED","UNHEALTHY"].includes(String(raw.status))) return;
  const store = activeStore(auth) ?? { generation:auth.generation, tenantId:auth.user.tenantId, principalId:auth.user.principalId, entries:new Map<string,Check>() };
  const previous = store.entries.get(String(entryId));
  if (previous && Date.parse(previous.checkedAt) > Date.parse(raw.checkedAt)) return;
  store.entries.set(String(entryId),{checkedAt:raw.checkedAt,status:String(raw.status),reason:checkReason(raw)});
  receipts.set(auth,store);
}
