import { checkScope, type SessionScope } from "./api";

export const bundleFiles = ["bundle.tar.zst", "release-trust.json", "release-trust.sig", "SHA256SUMS"] as const;
export type BundleFile = typeof bundleFiles[number];
export type BundleProfile = "lite" | "full";
export type BundleVersion = { versionNo: number; candidateSha256: string };
export type BundleSource = BundleVersion & { appCode: string };
export type BundleReceipt = BundleSource & {
  profile: BundleProfile;
  environment: "DEMO" | "REAL";
  publishRequestNo: string;
  reportId: string;
  contentDigest: string;
  releaseId: string;
  archiveSha256: string;
  trustVersion: number;
  rootFingerprint: string;
};

const candidateDigest = /^[a-f0-9]{64}$/;
const digest = /^sha256:[a-f0-9]{64}$/;

export function isBundleVersion(value: unknown): value is BundleVersion {
  if (!value || typeof value !== "object") return false;
  const row = value as Partial<BundleVersion>;
  return typeof row.versionNo === "number" && Number.isInteger(row.versionNo) &&
    row.versionNo > 0 && row.versionNo <= 2_147_483_647 &&
    typeof row.candidateSha256 === "string" && candidateDigest.test(row.candidateSha256);
}

function base(source: BundleSource) {
  if (!isBundleVersion(source) || !/^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/.test(source.appCode)) {
    throw new Error("已发布版本缺少有效的版本号或候选摘要");
  }
  return `/admin/apps/${source.appCode}/versions/${source.versionNo}/bundles`;
}

function selection(source: BundleSource) {
  return "?" + new URLSearchParams({ candidateSha256: source.candidateSha256 });
}

export function bundleExportPath(source: BundleSource) {
  return base(source) + selection(source);
}

export function readBundleReceipt(value: unknown, source: BundleSource, profile: BundleProfile): BundleReceipt {
  if (!value || typeof value !== "object") throw invalidReceipt();
  const receipt = value as Partial<BundleReceipt> & { files?: unknown };
  const files = receipt.files;
  if (receipt.appCode !== source.appCode || receipt.versionNo !== source.versionNo ||
      receipt.candidateSha256 !== source.candidateSha256 || receipt.profile !== profile ||
      (receipt.environment !== "DEMO" && receipt.environment !== "REAL") ||
      ![receipt.publishRequestNo, receipt.reportId].every(text => typeof text === "string" && text.trim()) ||
      ![receipt.releaseId, receipt.contentDigest, receipt.archiveSha256, receipt.rootFingerprint].every(
        value => typeof value === "string" && digest.test(value)) ||
      typeof receipt.trustVersion !== "number" || !Number.isSafeInteger(receipt.trustVersion) || receipt.trustVersion < 1 ||
      !Array.isArray(files) || files.length !== bundleFiles.length || !bundleFiles.every(file => files.includes(file))) {
    throw invalidReceipt();
  }
  return receipt as BundleReceipt;
}

function invalidReceipt() {
  return new Error("无法核对离线包回执，请重新导出");
}

export function bundleDownloadPath(receipt: BundleReceipt, file: BundleFile) {
  if (!digest.test(receipt.releaseId) || !bundleFiles.includes(file)) throw invalidReceipt();
  return `${base(receipt)}/${receipt.releaseId.slice("sha256:".length)}/${file}${selection(receipt)}`;
}

export async function fetchBundleFile(
  receipt: BundleReceipt, file: BundleFile, token: string, scope: SessionScope,
): Promise<Blob> {
  checkScope(scope);
  if (!token) throw new Error("请先登录");
  // The bearer stays on the bound gateway path, including when an upstream attempts to redirect.
  const response = await fetch(bundleDownloadPath(receipt, file), {
    headers: { Authorization: `Bearer ${token}` },
    credentials: "omit",
    redirect: "error",
    signal: scope.signal,
  });
  checkScope(scope);
  if (!response.ok) {
    const failure = await response.json().catch(() => null);
    checkScope(scope);
    const message = response.status === 401 ? "会话已失效，请重新连接" :
      response.status === 403 ? "当前账号没有此操作权限，请联系管理员。" :
      failure?.userMessage || failure?.message || `下载离线文件失败（${response.status}）`;
    throw Object.assign(new Error(message), { status: response.status });
  }
  const disposition = /^attachment;\s*filename=(?:"([A-Za-z0-9_.-]+)"|([A-Za-z0-9_.-]+))$/i
    .exec(response.headers.get("Content-Disposition") ?? "");
  if (response.headers.get("Content-Type") !== "application/octet-stream" || (disposition?.[1] ?? disposition?.[2]) !== file) {
    throw new Error("网关返回的交付文件与请求不符");
  }
  const bytes = await response.blob();
  checkScope(scope);
  if (!bytes.size) throw new Error("网关返回的交付文件为空");
  return bytes;
}
