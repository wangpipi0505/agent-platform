export function verifiedReplay(value: unknown, sessionId: string, runId: string): boolean {
  if (!/^r_[a-f0-9]{32}$/.test(runId) || !/^s_[a-f0-9]{32}$/.test(sessionId)) return false;
  const proof = (value as {readOnlyReplay?: {runId?: unknown; sessionId?: unknown}} | undefined)?.readOnlyReplay;
  return proof?.runId === runId && proof?.sessionId === sessionId;
}
