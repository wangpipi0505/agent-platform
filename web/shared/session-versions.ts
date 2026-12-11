type VersionView = {
  appCode?: string; versionNo?: unknown; appVersion?: number; sessionId?: string;
  configEnvironment?: string; configReleaseId?: string;
  configReleaseRef?: {configReleaseId?: string}; integrationProfileRef?: {environment?: string};
};

function positive(version: unknown): version is number {
  return typeof version === "number" && Number.isSafeInteger(version) && version > 0;
}

export function compareSessionVersion(fixed?: VersionView | null, online?: VersionView | null, xp?: VersionView | null) {
  if (!fixed?.appCode || fixed.appCode !== online?.appCode || !positive(fixed.versionNo) || !positive(online.versionNo)) return false;
  if (fixed.versionNo !== online.versionNo) return true;
  return !!(fixed.configReleaseId && fixed.configEnvironment && xp?.appCode === fixed.appCode &&
    xp.appVersion === online.versionNo && xp.integrationProfileRef?.environment === fixed.configEnvironment &&
    xp.configReleaseRef?.configReleaseId && xp.configReleaseRef.configReleaseId !== fixed.configReleaseId);
}

// Refresh only while this conversation is visible. Late reads cannot replace a newer comparison.
export function watchSessionVersion(fixed: VersionView, read: (path: string, signal: AbortSignal) => Promise<any>,
                                    visible: () => boolean, publish: (different: boolean) => void,
                                    source: "input-schema" | "sessions?mine=true&view=online-version" = "input-schema") {
  const base = "/v1/apps/" + encodeURIComponent(fixed.appCode || "");
  let active: AbortController | undefined;
  const refresh = async () => {
    active?.abort();
    if (!visible() || document.hidden) return;
    const request = active = new AbortController();
    try {
      const online = await read(base + "/" + source, request.signal);
      let xp;
      if (!compareSessionVersion(fixed, online) && fixed.configReleaseId && fixed.configEnvironment)
        xp = await read(base + "/experience?environment=" + encodeURIComponent(fixed.configEnvironment), request.signal);
      if (!request.signal.aborted) publish(compareSessionVersion(fixed, online, xp));
    } catch { if (!request.signal.aborted) publish(false); }
  };
  void refresh();
  const timer = window.setInterval(refresh, 60000);
  window.addEventListener("focus", refresh);
  document.addEventListener("visibilitychange", refresh);
  return () => {
    active?.abort(); clearInterval(timer);
    window.removeEventListener("focus", refresh);
    document.removeEventListener("visibilitychange", refresh);
  };
}
