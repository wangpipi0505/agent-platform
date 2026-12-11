type Receipt = {status?:unknown; isMock?:unknown; semantic?:unknown; synthetic?:unknown; meta?:unknown};
export function toolReceiptState(data: Receipt) {
  const meta = data.meta && typeof data.meta === "object" ? data.meta as Receipt : {};
  if (data.synthetic === true || data.semantic === "UNKNOWN" || data.status === "UNKNOWN") return "结果待核对";
  if (data.isMock === true || meta.isMock === true) return "模拟结果";
  const status=meta.status ?? data.status;
  if (status === "FAILED") return "工具调用失败";
  if (status === "SUCCEEDED") return (data.isMock === false || meta.isMock === false) ? "已返回结果" : "来源待核对";
  return "已收到回执";
}
