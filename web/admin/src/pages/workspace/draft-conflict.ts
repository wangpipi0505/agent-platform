export type DraftObject = Record<string, any>;
export type Side = "local" | "remote";
export type Choices = Record<string, Side>;
export interface DraftDifference {
  path: string;
  parts: string[];
  base: unknown;
  local: unknown;
  remote: unknown;
  sensitive: boolean;
  suggested?: Side;
}
export interface DraftConflict {
  base: DraftObject;
  local: DraftObject;
  remote: DraftObject;
  revision: number;
}

export const copyDraft = <T>(value: T): T => JSON.parse(JSON.stringify(value));
const record = (value: unknown): value is DraftObject =>
  value !== null && typeof value === "object" && !Array.isArray(value);
const own = (obj: DraftObject | undefined, key: string) => obj && Object.hasOwn(obj, key) ? obj[key] : undefined;

function equal(a: any, b: any): boolean {
  if (a === b) return true;
  if (Array.isArray(a) && Array.isArray(b))
    return a.length === b.length && a.every((v,i) => equal(v,b[i]));
  return record(a) && record(b) && Object.keys(a).length === Object.keys(b).length &&
    Object.keys(a).every(k => Object.hasOwn(b,k) && equal(a[k], b[k]));
}

// Merge array elements only when each position still identifies the same unique entity.
// An insertion, removal or reorder must be selected as a single collection.
function aligned(base: any, local: any, remote: any): boolean {
  if (![base,local,remote].every(Array.isArray) || base.length !== local.length || base.length !== remote.length) return false;
  return ["id","code","skillCode","pluginCode"].some(key => {
    const ids = base.map((row: any) => row?.[key]);
    return new Set(ids).size === ids.length && ids.every((id: unknown, i: number) =>
      (typeof id === "string" || typeof id === "number") && local[i]?.[key] === id && remote[i]?.[key] === id);
  });
}

const sensitiveKey = /permission|guard|role|scope|model|skill|tool|approv|rule|grant|policy|capabilit|plugin|classification|requiredLabels|credential|secret|definition/i;
function containsPolicy(value:unknown): boolean {
  if (Array.isArray(value)) return value.some(containsPolicy);
  return record(value) && Object.entries(value).some(([key,child]) => sensitiveKey.test(key) || containsPolicy(child));
}
export function compareDrafts(base: DraftObject, local: DraftObject, remote: DraftObject): DraftDifference[] {
  const rows: DraftDifference[] = [];
  const visit = (b: any, l: any, r: any, parts: string[]) => {
    if (equal(b,l) && equal(b,r)) return;
    if (record(l) && record(r) && (record(b) || b === undefined)) {
      const keys = new Set([...Object.keys(b ?? {}), ...Object.keys(l), ...Object.keys(r)]);
      for (const key of [...keys].sort()) visit(own(b,key),own(l,key),own(r,key),[...parts,key]);
      return;
    }
    if (aligned(b,l,r)) {
      b.forEach((v: any,i: number) => visit(v,l[i],r[i],[...parts,String(i)]));
      return;
    }
    const path = "/" + parts.map(k => k.replaceAll("~","~0").replaceAll("/","~1")).join("/");
    const sensitive = parts.some(p => sensitiveKey.test(p)) || [b,l,r].some(containsPolicy);
    const suggested = sensitive ? undefined : equal(l,r) || equal(b,l) ? "remote" : equal(b,r) ? "local" : undefined;
    rows.push({path,parts,base:b,local:l,remote:r,sensitive,suggested});
  };
  visit(base,local,remote,[]);
  return rows;
}

export function mergeDrafts(remote: DraftObject, rows: DraftDifference[], choices: Choices): DraftObject {
  const result = copyDraft(remote);
  for (const row of rows) {
    const side = Object.hasOwn(choices, row.path) ? choices[row.path] : row.suggested;
    if (side !== "remote" && side !== "local") throw new Error("请逐项选择需要保留的值");
    if (side === "remote") continue;
    const parent = row.parts.slice(0,-1).reduce((obj,key) => obj[key],result);
    const key = row.parts[row.parts.length - 1];
    if (row.local === undefined) delete parent[key];
    else Object.defineProperty(parent,key,{value:copyDraft(row.local),writable:true,enumerable:true,configurable:true});
  }
  return result;
}
