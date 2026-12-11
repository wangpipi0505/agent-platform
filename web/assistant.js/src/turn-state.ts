export type PendingTurn = { key: string; id: string };
export function requestForTurn(previous: PendingTurn | undefined, scope: string, inputs: unknown): PendingTurn {
 const key = JSON.stringify([scope,inputs]);
 return previous?.key === key ? previous : {key,id:crypto.randomUUID()};
}
export function enterSends(e: Pick<KeyboardEvent,'key'|'shiftKey'|'isComposing'|'keyCode'|'ctrlKey'|'metaKey'|'altKey'>) {
 return e.key==='Enter' && !e.shiftKey && !e.ctrlKey && !e.metaKey && !e.altKey && !e.isComposing && e.keyCode!==229;
}
export function historyTitle(value: unknown, ordinal: number) {
 return typeof value==='string' && value.trim() ? value.trim().slice(0,96) : '对话 '+ordinal;
}
