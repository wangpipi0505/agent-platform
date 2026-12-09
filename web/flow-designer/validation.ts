import Ajv2020 from "ajv/dist/2020";
import schema from "../../contracts/graph-definition.schema.json";
// Shared schema is the structural authority. Node IDs only annotate errors for navigation.
const validate = new Ajv2020({ allErrors: true, strict: false }).compile(
  schema,
);
export function definitionIssues(
  value: any,
): { nodeId?: string; message: string; path: string }[] {
  if (!validate(value)) return (validate.errors || []).map((e) => {
    const index = e.instancePath.match(/^\/nodes\/(\d+)/)?.[1];
    const path = e.keyword === "required" ? e.instancePath + "/" + e.params.missingProperty : e.instancePath;
    return {
      nodeId: index === undefined ? undefined : value?.nodes?.[Number(index)]?.id,
      path,
      message: e.keyword === "required" ? "缺少必填项 " + path : `${path || "/"} ${e.message}`,
    };
  });
  const issues: { nodeId?: string; message: string; path: string }[] = [];
  const { nodes, edges, entry } = value as unknown as {
    nodes: { id: string; type: string }[];
    edges: { from: string; to: string }[];
    entry: string;
  };
  const outgoing = new Map<string, string[]>(nodes.map(({ id }) => [id, []]));
  const incoming = new Map<string, number>(nodes.map(({ id }) => [id, 0]));
  if (outgoing.size !== nodes.length) issues.push({ message: "节点编码不能重复", path: "/nodes" });
  const starts = nodes.filter(({ type }) => type === "START");
  const ends = nodes.filter(({ type }) => type === "END");
  if (starts.length !== 1 || starts[0]?.id !== entry)
    issues.push({ nodeId: starts[0]?.id, message: "请保留一个开始节点并设为流程入口", path: "/entry" });
  if (ends.length !== 1)
    issues.push({ nodeId: ends[0]?.id, message: "请保留一个结束节点", path: "/nodes" });
  edges.forEach(({ from, to }, index) => {
    if (!outgoing.has(from) || !incoming.has(to)) {
      issues.push({ nodeId: outgoing.has(from) ? from : incoming.has(to) ? to : undefined,
        path: `/edges/${index}/${outgoing.has(from) ? "to" : "from"}`, message: "连线引用的节点不存在" });
      return;
    }
    outgoing.get(from)!.push(to);
    incoming.set(to, incoming.get(to)! + 1);
  });
  const queue = nodes.filter(({ id }) => incoming.get(id) === 0).map(({ id }) => id);
  for (let index = 0; index < queue.length; index++) {
    for (const target of outgoing.get(queue[index]) ?? []) {
      const remaining = incoming.get(target)! - 1;
      incoming.set(target, remaining);
      if (remaining === 0) queue.push(target);
    }
  }
  const unresolved = nodes.find(({ id }) => (incoming.get(id) ?? 0) > 0);
  if (unresolved) issues.push({ nodeId: unresolved.id, message: "存在环路，请检查此节点及上游连线", path: "/edges" });
  const reached = new Set([entry]);
  const next = [...reached];
  for (let index = 0; index < next.length; index++) {
    for (const target of outgoing.get(next[index]) ?? []) {
      if (!reached.has(target)) {
        reached.add(target);
        next.push(target);
      }
    }
  }
  nodes.filter(({ id }) => !reached.has(id)).forEach(({ id }) =>
    issues.push({ nodeId: id, message: "从开始节点不可到达，请补齐连线", path: "/edges" }));
  return issues;
}
export function validateDefinition(value: unknown) {
  return definitionIssues(value)
    .map((e) => e.message)
    .join("\n");
}
