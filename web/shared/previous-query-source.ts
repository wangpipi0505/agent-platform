const localTime = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false
});

export function previousQueryLabel(at: unknown): string {
  if (typeof at !== 'string' || !/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?Z$/.test(at)) return '';
  const time = Date.parse(at);
  return Number.isFinite(time) ? '上轮查询于 ' + localTime.format(time) + ' · 本轮未重新查询' : '';
}
