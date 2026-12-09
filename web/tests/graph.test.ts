import { it, expect } from "vitest";
import { mergeGraph, splitGraph } from "../flow-designer/transform";
import { nodeIssues, nodeTypes } from "../flow-designer/node-metadata";
it("editing graph preserves graph-level join and execution contract", () => {
  const d = {
    definitionVersion: "1.0",
    trigger: "TASK",
    entry: "s",
    inputs: [],
    outputs: [],
    nodes: [{ id: "s", type: "START" }],
    edges: [],
    joins: [],
    executionRules: { parallel: true, maxParallel: 4, cyclesForbidden: true },
  };
  expect(splitGraph(mergeGraph(d, {}), d).definition).toEqual(d);
});

it("offers executable node types and reports reserved nodes in older definitions", () => {
  expect(nodeTypes.map(({ type }) => type)).not.toContain("ONTOLOGY");
  expect(nodeTypes.map(({ type }) => type)).not.toContain("AGENT");
  const definition = {
    definitionVersion: "1.0",
    trigger: "TASK",
    entry: "start",
    inputs: [],
    outputs: [],
    nodes: [
      { id: "start", type: "START" },
      { id: "legacy", type: "ONTOLOGY" },
      { id: "end", type: "END" },
    ],
    edges: [{ from: "start", to: "legacy" }, { from: "legacy", to: "end" }],
    joins: [],
    executionRules: { parallel: false, maxParallel: 1, cyclesForbidden: true },
  };
  expect(nodeIssues(definition)).toContainEqual(expect.objectContaining({
    nodeId: "legacy",
    message: expect.stringContaining("不可执行"),
  }));
});

it("lays out unpositioned branch nodes on separate rows and keeps saved positions", () => {
  const definition = {
    definitionVersion: "1.0",
    trigger: "TASK",
    entry: "start",
    inputs: [],
    outputs: [],
    nodes: ["start", "yes", "no", "end"].map((id) => ({ id, type: "CODE" })),
    edges: [
      { from: "start", to: "yes" }, { from: "start", to: "no" },
      { from: "yes", to: "end" }, { from: "no", to: "end" },
    ],
  };
  const { layout } = splitGraph(mergeGraph(definition));
  expect(layout.yes.x).toBe(layout.no.x);
  expect(layout.yes.y).not.toBe(layout.no.y);
  expect(layout.end.x).toBeGreaterThan(layout.yes.x);
  expect(splitGraph(mergeGraph(definition, { no: { x: 300, y: 260 } })).layout.no)
    .toEqual({ x: 300, y: 260 });
});

it("points to nodes and fields for cycles and unresolved edges", () => {
  const definition = {
    definitionVersion: "1.0", trigger: "TASK", entry: "start",
    nodes: [{ id: "start", type: "START" }, { id: "loop", type: "CODE", expression: "1" }, { id: "end", type: "END" }],
    edges: [{ from: "start", to: "loop" }, { from: "loop", to: "loop" }, { from: "loop", to: "missing" }],
    joins: [], executionRules: { parallel: false, maxParallel: 1, cyclesForbidden: true },
  };
  const issues = nodeIssues(definition);
  expect(issues).toContainEqual(expect.objectContaining({ nodeId: "loop", path: "/edges/2/to" }));
  expect(issues).toContainEqual(expect.objectContaining({ nodeId: "loop", message: expect.stringContaining("环路") }));
  expect(issues).toContainEqual(expect.objectContaining({ nodeId: "end", message: expect.stringContaining("不可到达") }));
});
