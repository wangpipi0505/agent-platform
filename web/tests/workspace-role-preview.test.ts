import { expect, it } from "vitest";
import { roleImpact } from "../admin/src/workspace-role-preview";
const row = { code:"catalogue", enabled:true, profiles:["desk"] };
const published = { status:"PUBLISHED", guard:{roles:["EDITOR"]} };
it("仅以登录身份已经拥有的一个角色试算应用与精确技能契约", () => {
  expect(roleImpact("OTHER", ["EDITOR"], {}, row, published, "")).toBe("未授予此角色");
  expect(roleImpact("EDITOR", ["EDITOR"], {roles:["EDITOR","REVIEWER"]}, row, published, "")).toBe("应用角色不匹配");
  expect(roleImpact("EDITOR", ["EDITOR"], {roles:["EDITOR","REVIEWER"],rolesMode:"any"}, row, published, "")).toBe("角色条件满足");
  expect(roleImpact("EDITOR", ["EDITOR"], {}, row, { ...published, guard:{roles:["REVIEWER"]}}, "")).toBe("技能角色不匹配");
  expect(roleImpact("ADMIN", ["ADMIN"], {}, row, {...published, guard:{roles:["REVIEWER"], attributes:{region:[]}}}, "")).toBe("需核验账号数据范围");
});
it("草稿开关、工具档案和无法核实的版本分别标记", () => {
  expect(roleImpact("EDITOR", ["EDITOR"], {}, {...row, enabled:false}, published, "")).toBe("草稿已关闭");
  expect(roleImpact("EDITOR", ["EDITOR"], {}, row, published, "other")).toBe("不在当前工具档案");
  expect(roleImpact("EDITOR", ["EDITOR"], {}, row, undefined, "")).toBe("缺少可核验的技能版本");
});
