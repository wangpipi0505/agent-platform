import { expect, it } from "vitest";
import { menuEntries, navigationDecision, pageByKey } from "../admin/src/page-access";

it("separates the four management menus and treats each parameter template as its own entitlement", () => {
  const builder = ["/apps", "/runs", "/skills", "/model/prompt-templates", "/assets/rules",
    "/integration/console", "/approvals", "/evaluations"];
  const operator = ["/operations", "/runs", "/services", "/tasks", "/approvals", "/statistics", "/audit"];
  const menus = menuEntries();
  for (const [role, pages, count] of [
    ["ADMIN", menus.map(entry => entry.path), 20],
    ["BUILDER", builder, 8],
    ["OPERATOR", operator, 7],
    ["USER", [], 0],
  ] as const) {
    const matches = menus.filter(entry => navigationDecision(entry, { hasToken: true, roles: [role], pages }).allow);
    expect(matches).toHaveLength(count);
    expect(new Set(matches.map(entry => entry.path))).toEqual(new Set(pages));
  }
  expect(navigationDecision(pageByKey["app-run-record"], { hasToken: true, roles: ["BUILDER"], pages: ["/apps"] }))
    .toEqual({ allow: false, reason: "role" });
  expect(navigationDecision(pageByKey["app-run-record"], { hasToken: true, roles: ["BUILDER"],
    pages: ["/apps/:code/records/:runId"] })).toEqual({ allow: true });
  expect(navigationDecision(pageByKey.skills, { hasToken: true, roles: ["USER"] }))
    .toEqual({ allow: false, reason: "role" });
});

it("opens the diagnostic deep link only after session verification without adding a global menu", () => {
  const diagnostic = pageByKey["diagnostics-workbench"];
  expect(diagnostic.path).toBe("/diagnostics");
  expect(menuEntries().some(entry => entry.key === diagnostic.key)).toBe(false);
  expect(navigationDecision(diagnostic, { hasToken: false, roles: ["ADMIN"], pages: ["/diagnostics"] }))
    .toEqual({ allow: false, reason: "session" });
  expect(navigationDecision(diagnostic, { hasToken: true, roles: ["USER"], pages: [] }))
    .toEqual({ allow: true });
  expect(navigationDecision(pageByKey["runs"], { hasToken: true, roles: ["USER"], pages: [] }))
    .toEqual({ allow: false, reason: "role" });
});
