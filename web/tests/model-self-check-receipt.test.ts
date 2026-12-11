import {expect,it} from "vitest";
import { rememberSelfCheck, readSelfCheck } from "../admin/src/model-self-check-receipt";
it("同一登录按模型读取服务端检查快照，切换身份或代次即失效", () => {
  const current={generation:3,user:{tenantId:"local",principalId:"editor"}};
  const receipt={entryId:7,model:"directory",status:"UNHEALTHY",checkedAt:"2026-12-11T05:00:00Z",reason:"配置未通过",other:"omit"};
  rememberSelfCheck(current,7,receipt);
  expect(readSelfCheck(current,7)).toEqual({checkedAt:receipt.checkedAt,status:receipt.status,reason:receipt.reason});
  expect(readSelfCheck(current,8)).toBeUndefined();
  expect(readSelfCheck({...current,user:{...current.user,principalId:"other"}},7)).toBeUndefined();
  current.generation++;
  expect(readSelfCheck(current,7)).toBeUndefined();
});
it("拒绝无时间、错条目或未知身份的回执", () => {
  const current={generation:7,user:{tenantId:"test",principalId:"test"}};
  rememberSelfCheck(current,7,{entryId:8,checkedAt:"2026-12-11T05:00:00Z",status:"HEALTHY"});
  rememberSelfCheck(current,7,{entryId:7,checkedAt:"?",status:"HEALTHY"});
  expect(readSelfCheck(current,7)).toBeUndefined();
});
