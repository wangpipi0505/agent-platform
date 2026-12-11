const decimal = new Intl.NumberFormat("en-US", { maximumFractionDigits: 1, useGrouping: false });
const K = 1024;
const M = K * K;

function compactTokens(value: number): string {
  if (value < K) return String(value);
  const unit = value >= M ? M : K;
  const n = value / unit;
  const short = n < 100 ? decimal.format(n) : String(Math.round(n));
  if (unit === K && short === "1024") return "1M";
  return short + (unit === M ? "M" : "K");
}

function percentLabel(value: number): string {
  if (value > 0 && value < 1) return "<1%";
  if (value > 99 && value < 100) return ">99%";
  return Math.round(value) + "%";
}
const count = (v: unknown): v is number => typeof v === "number" && Number.isSafeInteger(v) && v >= 0;
interface MeterDisplay {
  activity: string;
  context: string;
  capacityHint: string;
  cache: string;
}

const unavailable: MeterDisplay = { activity: "— tok/s · 累计 —", context: "—", capacityHint: "", cache: "" };
const empty = { ...unavailable, activity: "— tok/s · 累计 0" };

export function meterDisplay(raw: unknown): MeterDisplay {
  const r = raw as Record<string, unknown> | null;
  if (!r || !count(r.turns) || !count(r.calls) || !count(r.reportedCalls) || r.reportedCalls > r.calls) return unavailable;
  const rate = r.lastOutputPerSecond;
  const speed = typeof rate === "number" && Number.isFinite(rate) && rate >= 0 ? decimal.format(rate) : "—";
  const total = count(r.totalTokens) ? compactTokens(r.totalTokens) : r.turns === 0 && r.calls === 0 ? "0" : "—";
  let context = "—";
  let capacityHint = "";
  if (count(r.contextWindow) && r.contextWindow > 0 && count(r.lastTotalTokens)) {
    context = percentLabel(100 * r.lastTotalTokens / r.contextWindow);
    capacityHint = compactTokens(r.lastTotalTokens) + " / " + compactTokens(r.contextWindow);
  }
  const hit = r.cacheHitPercent;
  const cache = typeof hit === "number" && hit >= 0 && hit <= 100 ? "命中 " + percentLabel(hit) : "";
  return { activity: `${speed} tok/s · 累计 ${total}`, context, capacityHint, cache };
}

type ReadUsage = (path: string, signal: AbortSignal) => Promise<unknown>;

/** Replace the complete server snapshot. Superseded reads cannot repaint a different session. */
export function observeSessionUsage(read: ReadUsage, show: (value: MeterDisplay) => void) {
  let selected: string | undefined;
  let busy = false;
  let request: AbortController | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;
  function cancel() {
    clearTimeout(timer);
    request?.abort();
    request = undefined;
  }
  async function refresh(path: string) {
    const current = new AbortController();
    request = current;
    try {
      const snapshot = await read(path, current.signal);
      if (!current.signal.aborted) show(meterDisplay(snapshot));
    } catch {
      if (!current.signal.aborted) show(unavailable);
    } finally {
      if (!current.signal.aborted) {
        request = undefined;
        timer = setTimeout(() => void refresh(path), busy ? 1200 : 20000);
      }
    }
  }
  return {
    select(path: string, active: boolean) {
      if (path === selected && active === busy) return;
      const changed = path !== selected;
      cancel();
      selected = path;
      busy = active;
      if (!path) { show(empty); return; }
      if (changed) show(unavailable);
      void refresh(path);
    },
    stop() { cancel(); selected = undefined; busy = false; }
  };
}

export function sessionUsagePath(app: string, id: string) {
  return id ? "/v1/apps/" + encodeURIComponent(app) + "/sessions/" + encodeURIComponent(id) + "?view=usage" : "";
}

let nextHintId = 0;

export function mountTokenMeter(host: HTMLElement, read: ReadUsage) {
  const line = document.createElement("p");
  line.className = "session-token-meter";
  const activity = document.createTextNode("");
  const context = document.createElement("span");
  context.className = "session-token-context";
  const percent = document.createTextNode("");
  const hint = document.createElement("span");
  hint.className = "session-token-hint";
  hint.setAttribute("role", "tooltip");
  hint.id = "session-token-hint-" + (++nextHintId);
  const cache = document.createTextNode("");
  context.append(percent, hint);
  line.append(activity, context, cache);
  host.replaceChildren(line);
  const meter = observeSessionUsage(read, value => {
    activity.data = value.activity + " · ";
    percent.data = "上下文 " + value.context;
    cache.data = value.cache ? " · " + value.cache : "";
    hint.textContent = value.capacityHint;
    if (value.capacityHint) {
      context.tabIndex = 0;
      context.setAttribute("aria-describedby", hint.id);
    } else {
      context.removeAttribute("tabindex");
      context.removeAttribute("aria-describedby");
    }
  });
  return {
    select(app: string, id: string, active: boolean) {
      meter.select(sessionUsagePath(app, id), active);
    },
    stop: meter.stop
  };
}
