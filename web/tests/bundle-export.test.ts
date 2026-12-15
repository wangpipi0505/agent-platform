import { afterEach, expect, it, vi } from "vitest";
import {
  bundleDownloadPath, bundleExportPath, bundleFiles, fetchBundleFile, readBundleReceipt,
  type BundleFile, type BundleSource,
} from "../shared/api-bundles";

const source: BundleSource = { appCode: "um-assistant", versionNo: 3, candidateSha256: "a".repeat(64) };
const releaseDigest = "b".repeat(64);
const verified = {
  ...source, profile: "lite", environment: "DEMO", publishRequestNo: "signed-test", reportId: "test-report",
  releaseId: "sha256:" + releaseDigest, contentDigest: "sha256:" + "c".repeat(64),
  archiveSha256: "sha256:" + "d".repeat(64), rootFingerprint: "sha256:" + "e".repeat(64),
  trustVersion: 2, files: [...bundleFiles],
};
const receipt = readBundleReceipt(verified, source, "lite");

afterEach(() => {
  vi.unstubAllGlobals();
});

it("binds export and downloads to the frozen version, candidate and release", () => {
  expect(bundleExportPath(source)).toBe("/admin/apps/um-assistant/versions/3/bundles?candidateSha256=" + source.candidateSha256);
  for (const file of bundleFiles) {
    expect(bundleDownloadPath(receipt, file)).toBe(
      `/admin/apps/um-assistant/versions/3/bundles/${releaseDigest}/${file}?candidateSha256=${source.candidateSha256}`,
    );
  }
  expect(() => bundleExportPath({ ...source, appCode: "other/versions/3" })).toThrow();
  expect(() => bundleDownloadPath(receipt, "https://invalid.test/test" as BundleFile)).toThrow();
});

it("rejects a receipt for a different version, candidate, profile or delivery file set", () => {
  const rejected = [
    { appCode: "another-app" }, { versionNo: 4 }, { candidateSha256: "0".repeat(64) },
    { profile: "full" }, { files: [...bundleFiles.slice(1), "https://invalid.test/test"] },
    { files: [bundleFiles[0], ...bundleFiles.slice(0, 3)] }, { trustVersion: 0 },
  ];
  for (const changed of rejected) {
    expect(() => readBundleReceipt({ ...verified, ...changed }, source, "lite")).toThrow("无法核对离线包回执");
  }
});

it("downloads only a matching attachment through the same-origin bearer path", async () => {
  const file = bundleFiles[0];
  const response = new Response("bytes", { headers: {
    "Content-Type": "application/octet-stream", "Content-Disposition": 'attachment; filename="bundle.tar.zst"',
  } });
  const wire = vi.fn(async () => response);
  vi.stubGlobal("fetch", wire);
  const scope = { signal: new AbortController().signal, current: () => true };
  expect(await (await fetchBundleFile(receipt, file, "fixture-token", scope)).text()).toBe("bytes");
  expect(wire).toHaveBeenCalledWith(bundleDownloadPath(receipt, file), {
    credentials: "omit", redirect: "error", signal: scope.signal, headers: { Authorization: "Bearer fixture-token" },
  });
});

it("rejects a wrong filename and a reply that finishes after the session stops", async () => {
  const file = bundleFiles[0];
  const controller = new AbortController();
  const scope = { signal: controller.signal, current: () => true };
  vi.stubGlobal("fetch", vi.fn(async () => new Response("unrelated", { headers: {
    "Content-Type": "application/octet-stream", "Content-Disposition": 'attachment; filename="not-the-package.tar.zst"',
  } })));
  await expect(fetchBundleFile(receipt, file, "fixture-token", scope)).rejects.toThrow("与请求不符");
  vi.stubGlobal("fetch", vi.fn(async () => {
    controller.abort();
    return new Response("bytes", { headers: {
      "Content-Type": "application/octet-stream", "Content-Disposition": 'attachment; filename="bundle.tar.zst"',
    } });
  }));
  await expect(fetchBundleFile(receipt, file, "fixture-token", scope)).rejects.toMatchObject({ name: "AbortError" });
});
