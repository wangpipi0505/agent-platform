import { expect, it } from "vitest";
import { compareDrafts, mergeDrafts } from "../admin/src/pages/workspace/draft-conflict";

it("preserves independent edits, deleted keys, explicit null and unknown fields", () => {
  const base = { text: "old", extra: { keep: 1, drop: 2 }, value: "old" };
  const mine = { text: "mine", extra: { keep: 1 }, value: null };
  const server = { ...base, extra: { ...base.extra, remote: true } };
  const rows = compareDrafts(base, mine, server);
  expect(mergeDrafts(server, rows, {})).toEqual({ text:"mine", extra:{ keep:1, remote:true }, value:null });
  expect(base.extra).toHaveProperty("drop");
});

it("requires an explicit choice for overlapping or sensitive edits, including a second race", () => {
  const base = { description: "A", guard:{roles:["USER"]} };
  const mine = { description: "B", guard:{roles:["USER","BUILDER"]} };
  const latest = { ...base, description:"C" };
  const rows = compareDrafts(base, mine, latest);
  expect(() => mergeDrafts(latest, rows, {})).toThrow();
  const chosen = mergeDrafts(latest, rows, {"/description":"local", "/guard/roles":"remote"});
  expect(chosen).toEqual({ ...latest, description:"B" });
  const advanced = { ...latest, description:"D" };
  expect(() => mergeDrafts(advanced, compareDrafts(latest,chosen,advanced),{})).toThrow();
});

it("compares object keys independent of order and never pairs reordered references by index", () => {
  const refs = [{code:"a",text:"before"},{code:"b",text:"unchanged"}];
  expect(compareDrafts({a:1,b:2}, {b:2,a:1}, {a:1,b:2})).toEqual([]);
  expect(compareDrafts({refs},{refs:[{code:"a",text:"mine"}, refs[1]]},{refs}).map(r=>r.path)).toEqual(["/refs/0/text"]);
  expect(compareDrafts({refs},{refs:[refs[1],refs[0]]},{refs}).map(r=>r.path)).toEqual(["/refs"]);
});

it("requires explicit review for policies nested inside an atomic replacement", () => {
  const before = {inputs:[]};
  const rows = compareDrafts(before,{inputs:[{name:"private",guard:{roles:["ADMIN"]}}]},before);
  expect(rows).toHaveLength(1);
  expect(rows[0].sensitive).toBe(true);
  expect(() => mergeDrafts(before,rows,{})).toThrow();
});

it("changes literal JSON keys, including pointer punctuation, without modifying prototypes", () => {
  const mine = JSON.parse('{"__proto__":{"nested":1},"a/b~":2}');
  const rows = compareDrafts({},mine,{});
  const result = mergeDrafts({}, rows,{});
  expect(result).toEqual(mine);
  expect(Object.getPrototypeOf(result)).toBe(Object.prototype);
});
