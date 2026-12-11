import { expect, it } from "vitest";
import { toolReceiptState } from "../shared/tool-receipt-state";
it("distinguishes confirmed real, simulated, synthetic and unmarked historical receipts",()=>{
  expect(toolReceiptState({status:"SUCCEEDED"})).toBe("来源待核对");
  expect(toolReceiptState({status:"SUCCEEDED",isMock:"false"})).toBe("来源待核对");
  expect(toolReceiptState({status:"SUCCEEDED",isMock:false})).toBe("已返回结果");
  expect(toolReceiptState({status:"SUCCEEDED",isMock:true})).toBe("模拟结果");
  expect(toolReceiptState({status:"SUCCEEDED",isMock:false,synthetic:true})).toBe("结果待核对");
});
