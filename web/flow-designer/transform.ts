export type Definition = {
  definitionVersion: string;
  trigger: string;
  entry: string;
  inputs: any[];
  outputs: any[];
  nodes: any[];
  edges: any[];
  [key: string]: any;
};
export function splitGraph(graph: any, base?: Definition) {
  // Layout is deliberately excluded from semantic data: dragging cannot invalidate candidate digests.
  const nodes = graph.cells
    .filter((c: any) => !c.source)
    .map((c: any) => ({ ...c.data, id: c.id }));
  const edges = graph.cells
    .filter((c: any) => c.source)
    .map((c: any) => ({
      ...c.data,
      from: typeof c.source === "string" ? c.source : c.source.cell,
      to: typeof c.target === "string" ? c.target : c.target.cell,
    }));
  return {
    definition: {
      definitionVersion: "1.0",
      trigger: "TASK",
      inputs: [],
      outputs: [],
      joins: [],
      executionRules: {
        parallel: false,
        maxParallel: 1,
        cyclesForbidden: true,
      },
      ...base,
      entry:
        base?.entry && nodes.some((n: any) => n.id === base.entry)
          ? base.entry
          : nodes.find((n: any) => n.type === "START")?.id || "",
      nodes,
      edges,
    },
    layout: Object.fromEntries(
      graph.cells
        .filter((c: any) => !c.source)
        .map((c: any) => [c.id, c.position || { x: 0, y: 0 }]),
    ),
  };
}
export function mergeGraph(
  definition: Definition,
  layout: Record<string, any> = {},
) {
  const nodes = definition.nodes || [];
  const positions = defaultPositions(nodes, definition.edges || []);
  return {
    cells: [
      ...nodes.map((n: any) => ({
        id: n.id,
        shape: "rect",
        width: 164,
        height: 64,
        label: n.name || n.type,
        attrs: {
          body: {
            stroke: "var(--st-wait)",
            strokeWidth: 2,
            fill: "var(--surface)",
            rx: 6,
            ry: 6,
          },
          label: { fill: "var(--ink)", fontSize: 16 },
        },
        position: layout[n.id] || positions.get(n.id),
        data: n,
        ports: {
          groups: {
            in: { position: "left", attrs: { circle: { r: 5, magnet: "passive" } } },
            out: {
              position: "right",
              attrs: { circle: { r: 5, magnet: true } },
            },
          },
          items: [
            { id: "in", group: "in" },
            { id: "out", group: "out" },
          ],
        },
      })),
      ...(definition.edges || []).map((e: any, i: number) => ({
        id: "edge_" + i,
        shape: "edge",
        source: { cell: e.from, port: "out" },
        target: { cell: e.to, port: "in" },
        data: e,
      })),
    ],
  };
}

function defaultPositions(nodes: Definition["nodes"], edges: Definition["edges"]) {
  const links = new Map<string, string[]>(nodes.map(({ id }) => [id, []]));
  const incoming = new Map<string, number>(nodes.map(({ id }) => [id, 0]));
  for (const { from, to } of edges) {
    if (!links.has(from) || !incoming.has(to)) continue;
    links.get(from)!.push(to);
    incoming.set(to, incoming.get(to)! + 1);
  }
  const levels = new Map<string, number>();
  const ready = nodes.filter(({ id }) => incoming.get(id) === 0).map(({ id }) => id);
  for (let i = 0; i < ready.length; i++) {
    const id = ready[i];
    for (const next of links.get(id)!) {
      levels.set(next, Math.max(levels.get(next) ?? 0, (levels.get(id) ?? 0) + 1));
      const remaining = incoming.get(next)! - 1;
      incoming.set(next, remaining);
      if (!remaining) ready.push(next);
    }
  }
  const rows = new Map<number, number>();
  return new Map(nodes.map(({ id }) => {
    const column = levels.get(id) ?? 0;
    const row = rows.get(column) ?? 0;
    rows.set(column, row + 1);
    return [id, { x: 80 + column * 240, y: 100 + row * 120 }];
  }));
}
